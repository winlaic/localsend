import 'dart:async';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:localsend_app/provider/local_ip_provider.dart';
import 'package:localsend_app/provider/network/nearby_devices_provider.dart';
import 'package:localsend_app/provider/network/server/server_provider.dart';
import 'package:localsend_isolates/isolate.dart';
import 'package:localsend_isolates/model/session_status.dart';
import 'package:localsend_isolates/util/foreground_service.dart';
import 'package:logging/logging.dart';
import 'package:refena_flutter/refena_flutter.dart';

/// One receiver and one server per Android engine, also when started without a view.
class BackgroundReceiving {
  static const _channel = MethodChannel('org.localsend.localsend_app/receiving');
  static final _log = Logger('BackgroundReceiving');
  static final status = ValueNotifier<Map<String, dynamic>>({});
  static bool enabled = false;
  static bool _mounted = false;
  static bool _uiReady = false;
  static bool _attached = false;
  static bool _startedDiscovery = false;
  static bool _suspended = false;
  static late RefenaContainer _container;
  static Future<void>? _initializing;
  static String? _pending;
  static Timer? _timeout;

  static bool get inBackground =>
      Platform.isAndroid && enabled && (!_attached || !_uiReady || WidgetsBinding.instance.lifecycleState != AppLifecycleState.resumed);

  /// General Quick Save and browser upload settings only apply while the UI is visible.
  static bool mayAutoAccept({
    required bool message,
    required bool https,
    required bool favorite,
    required bool quickSaveFromFavorites,
  }) => !message && https && favorite && quickSaveFromFavorites;

  static Future<void> bind(RefenaContainer container, VoidCallback showUi) async {
    if (!Platform.isAndroid) {
      showUi();
      return;
    }
    _container = container;
    void attach() {
      _attached = true;
      if (!_mounted) {
        _mounted = true;
        showUi();
      }
    }

    _channel.setMethodCallHandler((call) async {
      switch (call.method) {
        case 'attached':
          attach();
        case 'detached':
          _attached = false;
        case 'enabled':
          await _start();
        case 'disabled':
          _setEnabled(false);
          final id = _pending;
          if (id != null) await _decide(id, false);
          if (!_attached) {
            await container.notifier(serverProvider).stopServer();
            container.redux(parentIsolateProvider).dispatch(IsolateDisposeAction());
          } else {
            if (WidgetsBinding.instance.lifecycleState != AppLifecycleState.resumed) {
              _suspended = true;
              await container.notifier(serverProvider).stopServer();
              if (WidgetsBinding.instance.lifecycleState == AppLifecycleState.resumed) await resumed();
            }
            await refresh();
          }
        case 'network':
          if (!enabled || container.read(serverProvider) == null) return;
          unawaited(container.redux(localIpProvider).dispatchAsync(FetchLocalIpAction()));
          await container.notifier(serverProvider).ensureRunning();
          if (!enabled || container.read(serverProvider) == null) return;
          container.redux(parentIsolateProvider).dispatch(IsolateDiscoveryRestartAction());
        case 'decision':
          await _decide(call.arguments['id'] as String, call.arguments['accept'] as bool);
      }
    });
    final initial = await _channel.invokeMapMethod<String, dynamic>('bind');
    if (initial?['enabled'] == true) await _start();
    if (initial?['attached'] == true) attach();
  }

  static void _setEnabled(bool value) {
    enabled = value;
    ForegroundService.receivingService = value ? (text) => _channel.invokeMethod<void>('transfer', text) : null;
  }

  static Future<void> _start() => _initializing ??= _startServer().whenComplete(() => _initializing = null);

  static Future<void> _startServer() async {
    _setEnabled(true);
    _suspended = false;
    try {
      if (_container.read(serverProvider) == null) {
        await _container.notifier(serverProvider).startServerFromSettings();
      }
      if (!enabled) return;
      if (_container.read(serverProvider) == null) throw StateError('Server unavailable');
      if (!_startedDiscovery) {
        _startedDiscovery = true;
        unawaited(_container.redux(nearbyDevicesProvider).dispatchAsync(StartDiscoveryListener()));
      }
      await _channel.invokeMethod<void>('ready', true);
      await refresh();
    } catch (e, stack) {
      _log.warning('Background receiving failed', e, stack);
      await _channel.invokeMethod<void>('failed');
    }
  }

  static Future<void> beforeUiStart() async {
    await _initializing;
  }

  static bool get discoveryStarted => _startedDiscovery;

  static void uiReady() {
    if (!Platform.isAndroid) return;
    _startedDiscovery = true;
    _uiReady = true;
    unawaited(resumed());
  }

  static Future<void> resumed() async {
    if (!Platform.isAndroid || !_uiReady) return;
    if (_suspended) {
      _suspended = false;
      await _container.notifier(serverProvider).startServerFromSettings();
    }
    await refresh();
    if (enabled && (status.value['notifications'] != true || status.value['lan'] != true)) {
      await command('disable');
      return;
    }
    _presentPending();
  }

  static Future<void> refresh() async {
    if (!Platform.isAndroid) return;
    status.value = await _channel.invokeMapMethod<String, dynamic>('status') ?? {};
  }

  static Future<void> command(String method, [Object? data]) async {
    await _channel.invokeMethod<void>(method, data);
    await refresh();
  }

  static Future<bool> settings(String target) async => await _channel.invokeMethod<bool>('settings', target) ?? false;

  static Future<String?> openBatterySettings(String target) => _channel.invokeMethod<String>('batterySettings', target);

  static Future<void> request(String id, String sender, int count, bool message) async {
    _pending = id;
    bool shown = false;
    try {
      shown = await _channel.invokeMethod<bool>('request', {'id': id, 'sender': sender, 'count': count, 'message': message}) ?? false;
    } on PlatformException catch (e) {
      _log.warning('Cannot display request', e);
    }
    if (id != _pending) return;
    if (!shown) {
      await _decide(id, false);
      return;
    }
    _timeout = Timer(const Duration(seconds: 90), () => unawaited(_decide(id, false)));
    _presentPending();
  }

  static void _presentPending() {
    final id = _pending;
    if (id == null || inBackground || !_uiReady) return;
    dismiss(id);
    _container.notifier(serverProvider).presentPending(id);
  }

  static Future<void> _decide(String id, bool accept) async {
    if (_pending != id) return;
    dismiss(id);
    final session = _container.read(serverProvider)?.session;
    if (session == null || session.sessionId != id || session.status != SessionStatus.waiting) return;
    final service = _container.notifier(serverProvider);
    if (accept && !session.isMessageRequest) {
      await service.acceptFileRequest({for (final f in session.files.values) f.file.id: f.file.fileName});
    } else {
      service.declineFileRequest();
    }
  }

  static bool dismiss(String id) {
    if (_pending != id) return false;
    _pending = null;
    _timeout?.cancel();
    unawaited(_channel.invokeMethod<void>('dismiss', id));
    return true;
  }

  static void completed(bool success) {
    if (enabled) unawaited(_channel.invokeMethod<void>('completed', success));
  }
}
