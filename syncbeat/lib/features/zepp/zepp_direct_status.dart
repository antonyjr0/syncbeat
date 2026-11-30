import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math';

import 'package:crypto/crypto.dart';

import 'zepp_adb_requests.dart';
import 'zepp_adb_stream.dart';
import 'zepp_diagnostics.dart';

/// Read fixed markers only. Never include bootstrap output in exceptions.
Future<int> exchangeDirectStatusBootstrap(
  Stream<List<int>> payload,
  Future<bool> Function(String) write,
  String credential,
) async {
  final lines = StreamIterator(
    payload
        .cast<List<int>>()
        .transform(utf8.decoder)
        .transform(const LineSplitter()),
  );
  try {
    if (!await lines.moveNext().timeout(const Duration(seconds: 5)) ||
        lines.current != 'SYNCBEAT_DIRECT_INPUT_V1') {
      throw const ZeppBootstrapException(
        'DIRECT_INPUT_UNAVAILABLE',
        'Il servizio locale non ha confermato il canale di autenticazione.',
      );
    }
    zeppDiagnostic('DIRECT_INPUT_READY');
    if (!await write('$credential\n').timeout(const Duration(seconds: 5))) {
      throw const ZeppBootstrapException(
        'DIRECT_INPUT_FAILED',
        'Autenticazione del bootstrap locale non riuscita.',
      );
    }
    if (!await lines.moveNext().timeout(const Duration(seconds: 5))) {
      throw const ZeppBootstrapException(
        'DIRECT_BOOTSTRAP_EXITED',
        'Il servizio locale è terminato durante la preparazione.',
      );
    }
    const prefix = 'SYNCBEAT_DIRECT_READY_V1:';
    final line = lines.current;
    final port = line.startsWith(prefix)
        ? int.tryParse(line.substring(prefix.length))
        : null;
    if (port == null || port < 1 || port > 65535) {
      throw const ZeppBootstrapException(
        'DIRECT_READY_INVALID',
        'Segnale di prontezza del servizio locale non valido.',
      );
    }
    zeppDiagnostic('DIRECT_BOOTSTRAP_READY');
    return port;
  } on TimeoutException {
    throw const ZeppBootstrapException(
      'DIRECT_BOOTSTRAP_TIMEOUT',
      'Il bootstrap del servizio locale non risponde entro il limite previsto.',
    );
  } on FormatException {
    throw const ZeppBootstrapException(
      'DIRECT_READY_INVALID',
      'Segnale di prontezza del servizio locale non valido.',
    );
  } finally {
    await lines.cancel();
  }
}

class ZeppDirectStatus {
  const ZeppDirectStatus({required this.uid, required this.pid});
  final int uid;
  final int pid;
}

/// Authenticated local session that survives the loss of the ADB transport.
class ZeppDirectStatusSession {
  ZeppDirectStatusSession._(this._socket, this._mac) {
    _subscription = _socket
        .cast<List<int>>()
        .transform(ascii.decoder)
        .transform(const LineSplitter())
        .listen(
          _receive,
          onDone: () => unawaited(close()),
          onError: (_) => unawaited(close()),
        );
  }

  final Socket _socket;
  final Hmac _mac;
  String? _context;

  String _sign(String message) =>
      base64Encode(_mac.convert(ascii.encode(message)).bytes);

  bool _verify(String message, String signature) {
    final expected = _sign(message);
    if (expected.length != signature.length) return false;
    var mismatch = 0;
    for (var index = 0; index < expected.length; index++) {
      mismatch |= expected.codeUnitAt(index) ^ signature.codeUnitAt(index);
    }
    return mismatch == 0;
  }

  void _receive(String line) {
    final context = _context;
    if (context == null) {
      _requests.receive(line);
      return;
    }
    final fields = line.split('|');
    if (fields.length != 3 ||
        !_verify('reply:$context:${fields[0]}:${fields[1]}', fields[2])) {
      unawaited(close());
      return;
    }
    _requests.receive('${fields[0]}|${fields[1]}');
  }

  late final StreamSubscription<String> _subscription;
  bool _closed = false;
  late final _requests = ZeppAdbRequests((line) async {
    if (_closed) return false;
    final context = _context;
    if (context == null) {
      _socket.add(ascii.encode(line));
    } else {
      final frame = line.trimRight();
      final separator = frame.indexOf('|');
      final id = frame.substring(0, separator);
      final command = frame.substring(separator + 1);
      final signature = _sign('request:$context:$id:$command');
      _socket.add(ascii.encode('$frame|$signature\n'));
    }
    await _socket.flush();
    return !_closed;
  }, replyTimeout: const Duration(seconds: 5));

  bool get connected => !_closed;

  Future<void> beginLease(int timeoutMillis) =>
      _leaseRequest('BEGIN $timeoutMillis');

  Future<void> ping() => _leaseRequest('PING');

  Future<void> restore() => _leaseRequest('RESTORE');

  Future<void> _leaseRequest(String command) async {
    try {
      await _requests.request(command);
    } catch (_) {
      throw const ZeppBootstrapException(
        'DIRECT_LEASE_FAILED',
        'Operazione sui permessi Zepp non confermata. Se il canale locale è interrotto, riattiva il Wi-Fi per il ripristino.',
      );
    }
  }

  static Future<ZeppDirectStatusSession> connect(
    int port,
    String credential,
  ) async {
    if (port < 1 || port > 65535) {
      throw const ZeppBootstrapException(
        'DIRECT_INVALID_ENDPOINT',
        'Indirizzo del canale locale non valido.',
      );
    }
    final key = base64Decode(credential);
    if (key.length != 32) throw const FormatException('Invalid credential');
    final mac = Hmac(sha256, key);
    key.fillRange(0, key.length, 0);
    final Socket socket;
    try {
      socket = await Socket.connect(
        InternetAddress.loopbackIPv4,
        port,
        timeout: const Duration(seconds: 5),
      );
    } catch (_) {
      throw const ZeppBootstrapException(
        'DIRECT_CONNECT_FAILED',
        'Collegamento al canale locale non riuscito. Prepara nuovamente il canale con Wi-Fi.',
      );
    }
    final session = ZeppDirectStatusSession._(socket, mac);
    try {
      final random = Random.secure();
      final nonce = List.generate(
        32,
        (_) => random.nextInt(256).toRadixString(16).padLeft(2, '0'),
      ).join();
      final hello = (await session._requests.request(
        'HELLO $nonce',
      )).split(':');
      if (hello.length != 3 ||
          !RegExp(r'^[A-Za-z0-9+/]{43}=$').hasMatch(hello[1])) {
        throw const FormatException('Invalid challenge');
      }
      final context = '$nonce:${hello[1]}';
      if (!session._verify('hello:$context', hello[2])) {
        throw const FormatException('Invalid server signature');
      }
      session._context = context;
      await session.readStatus();
      return session;
    } catch (_) {
      await session.close();
      throw const ZeppBootstrapException(
        'DIRECT_AUTH_FAILED',
        'Autenticazione del canale locale non confermata. Prepara nuovamente il canale con Wi-Fi.',
      );
    }
  }

  Future<ZeppDirectStatus> readStatus() async {
    try {
      if (_closed) throw StateError('Session ended');
      final fields = (await _requests.request('STATUS')).split(':');
      final uid = fields.length == 4 ? int.tryParse(fields[2]) : null;
      final pid = fields.length == 4 ? int.tryParse(fields[3]) : null;
      if (fields.length != 4 ||
          fields[0] != 'STATUS' ||
          fields[1] != '1' ||
          (uid != 2000 && uid != 0) ||
          pid == null ||
          pid < 1) {
        throw const FormatException('Invalid status');
      }
      zeppDiagnostic('DIRECT_STATUS_OK', pid: pid);
      return ZeppDirectStatus(uid: uid!, pid: pid);
    } catch (_) {
      await close();
      throw const ZeppBootstrapException(
        'DIRECT_UNAVAILABLE',
        'Canale locale non disponibile. Riattiva il Wi-Fi e prepara nuovamente il canale.',
      );
    }
  }

  Future<void> close() async {
    if (_closed) return;
    _closed = true;
    _requests.disconnected();
    _socket.destroy();
    await _subscription.cancel();
  }
}
