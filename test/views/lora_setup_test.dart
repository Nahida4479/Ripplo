import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:ripplo/mesh/dev/desktop_loopback_mesh.dart';
import 'package:ripplo/mesh/native_mesh_bridge.dart';
import 'package:ripplo/translations.dart';
import 'package:ripplo/ui/theme.dart';
import 'package:ripplo/ui/views/settings_view.dart';

import '../support/fixtures.dart';
import '../support/pump_screen.dart';

class SlowScanMesh extends DevMesh {
  SlowScanMesh() : super.memory(DevHub());

  final scan = Completer<List<LoraRadio>>();
  final picked = <String>[];
  void Function(Map<String, Object?>)? found;

  @override
  Unsub on(String event, void Function(Map<String, Object?> data) cb) {
    if (event != 'loraFound') return super.on(event, cb);
    found = cb;
    return () => found = null;
  }

  @override
  Future<List<LoraRadio>> loraScan() => scan.future;

  @override
  Future<void> loraConnect(String id) async => picked.add(id);
}

Future<SlowScanMesh> openSetup(WidgetTester tester) async {
  final mesh = SlowScanMesh();
  final s = scene('settings-updates');
  await pumpScreen(
    tester,
    SettingsView(
      state: s.state,
      mesh: mesh,
      controller: ScrollController(),
      android: true,
      theme: ThemeController(mode: 'dark'),
    ),
    theme: Brightness.dark,
    scene: s,
  );
  await tester.scrollUntilVisible(
    find.text(t('loraSetup')),
    200,
    scrollable: find.byType(Scrollable).first,
  );
  await tester.pump(const Duration(milliseconds: 100));
  await tester.tap(find.text(t('loraSetup')));
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 500));
  return mesh;
}

void main() {
  setUpAll(setUpGoldens);

  testWidgets('a radio can be picked while the search is still running', (
    tester,
  ) async {
    final mesh = await openSetup(tester);
    expect(find.text(t('loraScanning')), findsOneWidget);
    mesh.found!({
      'radios': [
        {'id': 'ble:1', 'name': 'Radio_1', 'link': 'ble'},
      ],
    });
    await tester.pump();
    expect(find.text(t('loraScanning')), findsOneWidget);
    await tester.tap(find.text('Radio_1 · ${t('loraBluetooth')}'));
    await tester.pump();
    expect(mesh.picked, ['ble:1']);
    mesh.scan.complete(const []);
    await tester.pump(const Duration(seconds: 5));
    expect(tester.takeException(), isNull);
  });

  testWidgets('the finished search replaces the partial list', (tester) async {
    final mesh = await openSetup(tester);
    mesh.found!({
      'radios': [
        {'id': 'ble:1', 'name': 'Radio_1', 'link': 'ble'},
        {'id': 'ble:2', 'name': 'Radio_2', 'link': 'ble'},
      ],
    });
    await tester.pump();
    mesh.scan.complete(const [
      LoraRadio(id: 'tcp:3', name: 'Radio_3', link: 'tcp'),
      LoraRadio(id: 'ble:2', name: 'Radio_2', link: 'ble'),
    ]);
    await tester.pump();
    await tester.pump();
    expect(find.text(t('loraScanning')), findsNothing);
    expect(find.text('Radio_1 · ${t('loraBluetooth')}'), findsNothing);
    expect(find.text('Radio_2 · ${t('loraBluetooth')}'), findsOneWidget);
    expect(find.text('Radio_3 · ${t('loraWifi')}'), findsOneWidget);
  });

  testWidgets('an empty search says so', (tester) async {
    final mesh = await openSetup(tester);
    mesh.scan.complete(const []);
    await tester.pump();
    await tester.pump();
    expect(find.text(t('loraNoRadios')), findsOneWidget);
  });
}
