import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:ripplo/translations.dart';
import 'package:ripplo/ui/theme.dart';
import 'package:ripplo/ui/views/settings_view.dart';

import '../support/fixtures.dart';
import '../support/pump_screen.dart';
import 'settings_view_golden_test.dart' show FakeMesh;

void main() {
  setUpAll(setUpGoldens);
  for (final w in [320.0, 360.0, 412.0]) {
    testWidgets('update row fits at $w', (tester) async {
      final prev = locale.value;
      addTearDown(() => setLocale(prev));
      setLocale('pl');
      final s = scene('settings-updates');
      s.state.update.available = true;
      s.state.update.apkUrl = 'https://x/a.apk';
      final c = ScrollController();
      await pumpScreen(
        tester,
        SettingsView(
          state: s.state,
          mesh: FakeMesh(),
          controller: c,
          android: true,
          theme: ThemeController(mode: 'dark'),
        ),
        theme: Brightness.dark,
        scene: s,
      );
      tester.view.physicalSize = Size(w * 2, 1830);
      await tester.pump(const Duration(milliseconds: 100));
      await tester.scrollUntilVisible(
        find.text(t('install')),
        200,
        scrollable: find.byType(Scrollable).first,
      );
      expect(tester.takeException(), isNull);
      final r = tester.getRect(find.text(t('install')));
      expect(r.right, lessThanOrEqualTo(w));
    });
  }
}
