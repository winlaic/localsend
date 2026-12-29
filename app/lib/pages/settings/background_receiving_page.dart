import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:localsend_app/gen/strings.g.dart';
import 'package:localsend_app/pages/settings/battery_optimization_page.dart';
import 'package:localsend_app/util/native/background_receiving.dart';
import 'package:localsend_app/util/native/channel/android_channel.dart';
import 'package:permission_handler/permission_handler.dart';
import 'package:routerino/routerino.dart';

enum ReceivingRom {
  xiaomi,
  huawei,
  oppo,
  vivo,
  meizu,
  samsung,
  other
  ;

  static ReceivingRom detect(String brand) {
    final name = brand.toLowerCase();
    if (['xiaomi', 'redmi', 'poco'].any(name.contains)) return xiaomi;
    if (['huawei', 'honor'].any(name.contains)) return huawei;
    if (['oppo', 'oneplus', 'realme', 'oplus'].any(name.contains)) return oppo;
    if (['vivo', 'iqoo'].any(name.contains)) return vivo;
    if (name.contains('meizu')) return meizu;
    if (name.contains('samsung')) return samsung;
    return other;
  }

  String get guide {
    final labels = t.backgroundReceiving;
    return switch (this) {
      xiaomi => labels.xiaomi,
      huawei => labels.huawei,
      oppo => labels.oppo,
      vivo => labels.vivo,
      meizu => labels.meizu,
      samsung => labels.samsung,
      other => labels.other,
    };
  }

  String get batteryGuide {
    final labels = t.backgroundReceiving;
    return switch (this) {
      xiaomi => labels.batteryXiaomi,
      huawei => labels.batteryHuawei,
      oppo => labels.batteryOppo,
      vivo => labels.batteryVivo,
      meizu => labels.batteryMeizu,
      samsung => labels.samsung,
      other => labels.batteryOther,
    };
  }

  String get recents => switch (this) {
    xiaomi => t.backgroundReceiving.hold,
    huawei || meizu => t.backgroundReceiving.down,
    _ => t.backgroundReceiving.more,
  };
}

String receivingStatus(Map<String, dynamic> status) {
  final labels = t.backgroundReceiving;
  if (status['enabled'] != true) return labels.off;
  if (status['ready'] != true) return labels.starting;
  if (status['connected'] != true) return labels.waiting;
  return labels.online;
}

class BackgroundReceivingPage extends StatefulWidget {
  const BackgroundReceivingPage({super.key});

  @override
  State<BackgroundReceivingPage> createState() => _BackgroundReceivingPageState();
}

class _BackgroundReceivingPageState extends State<BackgroundReceivingPage> {
  bool _busy = false;
  late final Timer _timer;

  @override
  void initState() {
    super.initState();
    unawaited(BackgroundReceiving.refresh());
    _timer = Timer.periodic(const Duration(seconds: 20), (_) {
      if (BackgroundReceiving.status.value['temporary'] == true) unawaited(BackgroundReceiving.refresh());
    });
  }

  @override
  void dispose() {
    _timer.cancel();
    super.dispose();
  }

  void _notice(String text) {
    if (mounted) ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(text)));
  }

  Future<void> _change(String method, [Object? args]) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      if (method == 'enable') {
        await Permission.notification.request();
        if (!mounted) return;
        await requestLocalNetworkPermissionAndroid();
        await BackgroundReceiving.refresh();
        final status = BackgroundReceiving.status.value;
        if (status['notifications'] != true || status['lan'] != true) {
          _notice(t.backgroundReceiving.denied);
          return;
        }
        if (!mounted) return;
      }
      await BackgroundReceiving.command(method, args);
    } on PlatformException {
      _notice(t.backgroundReceiving.failed);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _open(String target) async {
    if (!await BackgroundReceiving.settings(target)) _notice(t.backgroundReceiving.fallback);
  }

  @override
  Widget build(BuildContext context) {
    final labels = t.backgroundReceiving;
    final theme = Theme.of(context);
    Widget heading(String title) => Padding(
      padding: const EdgeInsets.fromLTRB(16, 22, 16, 6),
      child: Text(title, style: theme.textTheme.titleSmall?.copyWith(color: theme.colorScheme.primary)),
    );
    Widget note(String text) => Padding(
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
      child: Text(text, style: theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.onSurfaceVariant)),
    );
    Widget link(IconData icon, String title, String subtitle, String target) => ListTile(
      leading: Icon(icon),
      title: Text(title),
      subtitle: Text(subtitle),
      trailing: const Icon(Icons.open_in_new, size: 18),
      onTap: () => _open(target),
    );

    return Scaffold(
      appBar: AppBar(title: Text(labels.title)),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 680),
            child: ValueListenableBuilder(
              valueListenable: BackgroundReceiving.status,
              builder: (context, status, _) {
                final enabled = status['enabled'] == true;
                final temporary = enabled && status['temporary'] == true;
                final persistent = enabled && !temporary;
                final rom = ReceivingRom.detect(status['brand'] as String? ?? '');
                final notifications = status['notifications'] == true;
                final minutes = ((status['remaining'] as int? ?? 0) / 60000).ceil();
                return ListView(
                  padding: const EdgeInsets.only(bottom: 24),
                  children: [
                    if (enabled)
                      ListTile(
                        leading: Icon(Icons.sensors, color: theme.colorScheme.primary),
                        title: Text(receivingStatus(status)),
                        subtitle: temporary ? Text(labels.minutes(n: minutes)) : null,
                      ),
                    SwitchListTile(
                      title: Text(labels.persistent),
                      subtitle: Text(labels.explain),
                      value: persistent,
                      onChanged: _busy ? null : (on) => _change(on ? 'enable' : 'disable'),
                    ),
                    SwitchListTile(
                      title: Text(labels.boot),
                      subtitle: Text(labels.bootNote),
                      value: persistent && status['boot'] == true,
                      onChanged: persistent && !_busy ? (on) => _change('boot', on) : null,
                    ),
                    if (!persistent)
                      Padding(
                        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 6),
                        child: OutlinedButton.icon(
                          onPressed: _busy ? null : () => temporary ? _change('disable') : _change('enable', {'temporary': true}),
                          icon: Icon(temporary ? Icons.stop_circle_outlined : Icons.timer_outlined),
                          label: Text(temporary ? labels.stop : labels.temporary),
                        ),
                      ),
                    note(labels.policy),
                    heading(labels.checks),
                    link(
                      notifications ? Icons.notifications_active_outlined : Icons.notifications_off_outlined,
                      labels.notifications,
                      notifications ? labels.allowed : labels.denied,
                      'notifications',
                    ),
                    if (status['lan'] == false) link(Icons.lan_outlined, labels.lan, labels.denied, 'details'),
                    ListTile(
                      leading: const Icon(Icons.battery_saver_outlined),
                      title: Text(labels.battery),
                      subtitle: Text(status['exempt'] == true ? labels.exempt : labels.batterySummary),
                      trailing: const Icon(Icons.chevron_right),
                      onTap: () async {
                        await context.push(() => BatteryOptimizationPage(vendorGuide: rom.batteryGuide));
                      },
                    ),
                    if (status['restricted'] == true) link(Icons.warning_amber, labels.details, labels.restricted, 'details'),
                    if (status['saving'] == true) note(labels.saving),
                    heading(labels.rom),
                    link(Icons.power_settings_new, labels.auto, rom.guide, 'boot'),
                    ListTile(leading: const Icon(Icons.lock_outline), title: Text(labels.lock), subtitle: Text(rom.recents)),
                    note(labels.manual),
                    Align(
                      alignment: AlignmentDirectional.centerStart,
                      child: TextButton.icon(
                        icon: const Icon(Icons.settings_outlined),
                        label: Text(labels.details),
                        onPressed: () => _open('details'),
                      ),
                    ),
                  ],
                );
              },
            ),
          ),
        ),
      ),
    );
  }
}
