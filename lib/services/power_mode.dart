import 'package:flutter/services.dart';

enum PowerMode {
  always('always', 'power_always', 'power_always_desc'),
  balanced('balanced', 'power_balanced', 'power_balanced_desc'),
  saver('saver', 'power_saver', 'power_saver_desc');

  const PowerMode(this.id, this.titleKey, this.descKey);

  final String id;
  final String titleKey;
  final String descKey;

  static PowerMode fromId(Object? id) => PowerMode.values.firstWhere(
    (m) => m.id == id,
    orElse: () => PowerMode.balanced,
  );
}

class PowerModeService {
  PowerModeService({MethodChannel? channel})
    : _ch = channel ?? const MethodChannel('ripplo/mesh', JSONMethodCodec());

  final MethodChannel _ch;

  Future<PowerMode> read() async {
    try {
      final r = await _ch.invokeMethod<Object?>('powerMode', <String, Object?>{});
      return PowerMode.fromId(r is Map ? r['mode'] : null);
    } catch (_) {
      return PowerMode.balanced;
    }
  }

  Future<void> write(PowerMode mode) async {
    try {
      await _ch.invokeMethod<Object?>('setPowerMode', {'mode': mode.id});
    } catch (_) {
      return;
    }
  }
}
