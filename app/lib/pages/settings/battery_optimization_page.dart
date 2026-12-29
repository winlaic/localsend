import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:localsend_app/gen/strings.g.dart';
import 'package:localsend_app/util/native/background_receiving.dart';
import 'package:localsend_app/util/ui/snackbar.dart';

class BatteryOptimizationPage extends StatefulWidget {
  final String vendorGuide;

  const BatteryOptimizationPage({required this.vendorGuide, super.key});

  @override
  State<BatteryOptimizationPage> createState() => _BatteryOptimizationPageState();
}

class _BatteryOptimizationPageState extends State<BatteryOptimizationPage> {
  bool _opening = false;

  @override
  void initState() {
    super.initState();
    // The app's lifecycle handler refreshes the same status when we return from Settings.
    unawaited(BackgroundReceiving.refresh());
  }

  Future<void> _open(String target) async {
    if (_opening) return;
    setState(() => _opening = true);
    final labels = t.backgroundReceiving;
    try {
      final opened = await BackgroundReceiving.openBatterySettings(target);
      if (!mounted) return;
      if (opened == 'exempt') {
        await BackgroundReceiving.refresh();
      } else if (opened != target) {
        final page = switch (opened) {
          'list' => labels.batteryList,
          'vendor' => labels.batteryVendor,
          'details' => labels.details,
          _ => null,
        };
        context.showSnackBar(page == null ? labels.batteryUnavailable : labels.batteryFallback(page: page));
      }
    } on PlatformException {
      if (mounted) context.showSnackBar(labels.batteryUnavailable);
    } finally {
      if (mounted) setState(() => _opening = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final labels = t.backgroundReceiving;
    final theme = Theme.of(context);

    Widget shortcut(IconData icon, String title, String description, String target) => ListTile(
      leading: Icon(icon),
      title: Text(title),
      subtitle: Text(description),
      trailing: const Icon(Icons.open_in_new, size: 18),
      onTap: _opening ? null : () => _open(target),
    );

    return Scaffold(
      appBar: AppBar(title: Text(labels.battery)),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 680),
            child: ValueListenableBuilder(
              valueListenable: BackgroundReceiving.status,
              builder: (context, status, _) {
                final exempt = status['exempt'] as bool?;
                final packageName = status['packageName'] as String?;
                return ListView(
                  padding: const EdgeInsets.only(bottom: 24),
                  children: [
                    if (exempt == null)
                      const LinearProgressIndicator()
                    else
                      ListTile(
                        leading: Icon(exempt ? Icons.check_circle_outline : Icons.battery_saver_outlined, color: theme.colorScheme.primary),
                        title: Semantics(liveRegion: true, child: Text(exempt ? labels.exempt : labels.notExempt)),
                        trailing: IconButton(
                          tooltip: labels.batteryRefresh,
                          icon: const Icon(Icons.refresh),
                          onPressed: BackgroundReceiving.refresh,
                        ),
                      ),
                    Padding(
                      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 6),
                      child: Text(labels.batteryIntro, style: theme.textTheme.bodyMedium),
                    ),
                    if (exempt == false)
                      Padding(
                        padding: const EdgeInsets.fromLTRB(16, 12, 16, 0),
                        child: FilledButton(
                          onPressed: _opening ? null : () => _open('request'),
                          child: Text(labels.batteryApply),
                        ),
                      ),
                    Padding(
                      padding: const EdgeInsets.fromLTRB(16, 24, 16, 4),
                      child: Text(labels.batteryMore, style: theme.textTheme.titleSmall?.copyWith(color: theme.colorScheme.primary)),
                    ),
                    shortcut(Icons.list_alt_outlined, labels.batteryList, labels.batteryNote, 'list'),
                    shortcut(Icons.settings_outlined, labels.batteryVendor, widget.vendorGuide, 'vendor'),
                    ExpansionTile(
                      key: const PageStorageKey('battery-adb'),
                      leading: const Icon(Icons.terminal),
                      title: Text(labels.adbTitle),
                      subtitle: Text(labels.adbSubtitle),
                      shape: const Border(),
                      childrenPadding: const EdgeInsets.fromLTRB(16, 6, 16, 0),
                      children: [
                        if (packageName == null || packageName.isEmpty)
                          Text(labels.adbMissing)
                        else ...[
                          Text(labels.adbGuide, style: theme.textTheme.bodySmall),
                          _AdbCommand(label: labels.adbAdd, command: 'adb shell cmd deviceidle whitelist +$packageName'),
                          _AdbCommand(label: labels.adbCheck, command: 'adb shell cmd deviceidle whitelist =$packageName'),
                          _AdbCommand(label: labels.adbRemove, command: 'adb shell cmd deviceidle whitelist -$packageName'),
                          if (exempt != null) Semantics(liveRegion: true, child: Text(exempt ? labels.exempt : labels.notExempt)),
                          TextButton.icon(
                            onPressed: BackgroundReceiving.refresh,
                            icon: const Icon(Icons.refresh),
                            label: Text(labels.batteryRefresh),
                          ),
                        ],
                      ],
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

class _AdbCommand extends StatelessWidget {
  final String label;
  final String command;
  const _AdbCommand({required this.label, required this.command});

  @override
  Widget build(BuildContext context) {
    return ListTile(
      contentPadding: EdgeInsets.zero,
      title: Text(label),
      // Keep the text scroll position separate from the surrounding ExpansionTile's boolean.
      subtitle: SelectableText(
        command,
        key: PageStorageKey(command),
        style: Theme.of(context).textTheme.bodySmall?.copyWith(fontFamily: 'monospace'),
      ),
      trailing: IconButton(
        tooltip: '${t.general.copy} · $label',
        icon: const Icon(Icons.copy_outlined, size: 20),
        onPressed: () async {
          await Clipboard.setData(ClipboardData(text: command));
          if (context.mounted) context.showSnackBar(t.general.copiedToClipboard);
        },
      ),
    );
  }
}
