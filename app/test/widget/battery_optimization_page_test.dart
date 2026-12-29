import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:localsend_app/gen/strings.g.dart';
import 'package:localsend_app/pages/settings/battery_optimization_page.dart';
import 'package:localsend_app/util/native/background_receiving.dart';

void main() {
  const package = 'org.localsend.localsend_app.winlaic.debug';
  const channel = MethodChannel('org.localsend.localsend_app/receiving');
  const page = MaterialApp(home: BatteryOptimizationPage(vendorGuide: 'Device-specific instructions'));
  final labels = t.backgroundReceiving;
  const status = {'exempt': false, 'packageName': package};

  setUp(() {
    BackgroundReceiving.status.value = status;
  });

  tearDown(() {
    BackgroundReceiving.status.value = {};
  });

  testWidgets('direct request is explicit and only system state confirms an exemption', (tester) async {
    final opened = <Object?>[];
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(channel, (call) async {
      expect(call.method, 'batterySettings');
      opened.add(call.arguments);
      return call.arguments;
    });
    await tester.pumpWidget(page);
    expect(opened, isEmpty);
    await tester.tap(find.text(labels.batteryApply));
    await tester.pumpAndSettle();
    expect(opened, ['request']);
    expect(find.text(labels.notExempt), findsOneWidget);
    BackgroundReceiving.status.value = {...status, 'exempt': true};
    await tester.pumpAndSettle();
    expect(find.text(labels.exempt), findsOneWidget);
    expect(find.text(labels.batteryApply), findsNothing);
    BackgroundReceiving.status.value = status;
    await tester.pumpAndSettle();
    expect(find.text(labels.batteryApply), findsOneWidget);
  });

  testWidgets('list and manufacturer shortcuts remain available if a direct request is unavailable', (tester) async {
    final opened = <Object?>[];
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(channel, (call) async {
      opened.add(call.arguments);
      return call.arguments == 'request' ? 'list' : call.arguments;
    });
    await tester.pumpWidget(page);
    await tester.tap(find.text(labels.batteryApply));
    await tester.pumpAndSettle();
    expect(find.text(labels.batteryFallback(page: labels.batteryList)), findsOneWidget);
    await tester.tap(find.text(labels.batteryList));
    await tester.pumpAndSettle();
    await tester.tap(find.text(labels.batteryVendor));
    await tester.pumpAndSettle();
    expect(opened, ['request', 'list', 'vendor']);
    expect(find.text(labels.notExempt), findsOneWidget);
  });

  testWidgets('each copy action uses the installed package and a single deviceidle operation', (tester) async {
    final clipboard = <String>[];
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
      if (call.method == 'Clipboard.setData') clipboard.add(call.arguments['text'] as String);
      return null;
    });
    await tester.binding.setSurfaceSize(const Size(320, 680));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    await tester.pumpWidget(page);
    await tester.scrollUntilVisible(find.text(labels.adbTitle), 160);
    await tester.pumpAndSettle();
    await tester.tap(find.text(labels.adbTitle));
    await tester.pumpAndSettle();
    for (final title in [labels.adbAdd, labels.adbCheck, labels.adbRemove]) {
      final button = find.byTooltip('${t.general.copy} · $title');
      await tester.ensureVisible(button);
      await tester.pumpAndSettle();
      await tester.tap(button);
      await tester.pumpAndSettle();
      await tester.pump(const Duration(seconds: 5));
      await tester.pumpAndSettle();
    }
    expect(clipboard, [
      for (final prefix in ['+', '=', '-']) 'adb shell cmd deviceidle whitelist $prefix$package',
    ]);
  });
}
