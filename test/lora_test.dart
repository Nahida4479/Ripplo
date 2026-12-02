import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:ripplo/mesh/dev/desktop_loopback_mesh.dart';
import 'package:ripplo/mesh/native_mesh_bridge.dart';
import 'core_contacts_test.dart' as ct hide main;

const codec = JSONMethodCodec();
const channel = MethodChannel('ripplo/mesh', codec);

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  final calls = <MethodCall>[];
  Object? Function(MethodCall) handler = (_) => null;

  setUp(() {
    calls.clear();
    handler = (_) => null;
    messenger.setMockMethodCallHandler(channel, (c) async {
      calls.add(c);
      final r = handler(c);
      if (r is Exception) throw r;
      return r;
    });
  });

  tearDown(() => messenger.setMockMethodCallHandler(channel, null));

  test('loraStatus parses', () async {
    handler = (_) => {
      'state': 'connected',
      'radio': {'id': 'a', 'name': 'Radio'},
      'link': 'tcp',
      'own': true,
      'auto': false,
      'hopLimit': 5,
      'nearby': 3,
      'surveyAt': 1700000000000,
    };
    final s = await MeshBridge().loraStatus();
    expect(s.state, 'connected');
    expect(s.radioName, 'Radio');
    expect(s.link, 'tcp');
    expect(s.own, isTrue);
    expect(s.auto, isFalse);
    expect(s.hopLimit, 5);
    expect(s.nearby, 3);
    expect(s.surveyAt, 1700000000000);
    expect(calls.single.method, 'loraStatus');
  });

  test('loraScan parses and sends nothing else', () async {
    handler = (_) => {
      'radios': [
        {'id': 'a', 'name': 'R1', 'link': 'ble'},
        {'id': 'b', 'name': 'R2', 'link': 'tcp'},
      ],
    };
    final r = await MeshBridge().loraScan();
    expect(r.map((e) => e.id), ['a', 'b']);
    expect(r[1].link, 'tcp');
  });

  test('errors fall back to off and empty', () async {
    handler = (_) => PlatformException(code: 'x');
    expect((await MeshBridge().loraStatus()).state, 'off');
    expect(await MeshBridge().loraScan(), isEmpty);
  });

  test('loraInfo parses and falls back to empty', () async {
    handler = (_) => {
      'state': 'scanning',
      'permitted': true,
      'scannedAt': 1700000000000,
      'seen': [
        {'id': 'a', 'name': 'R1', 'link': 'ble'},
      ],
      'error': 'boom',
      'tx': 3,
      'rx': 4,
    };
    final i = await MeshBridge().loraInfo();
    expect(calls.single.method, 'loraInfo');
    expect(i.state, 'scanning');
    expect(i.permitted, isTrue);
    expect(i.scannedAt, 1700000000000);
    expect(i.seen.single.name, 'R1');
    expect(i.error, 'boom');
    expect(i.tx, 3);
    expect(i.rx, 4);
    handler = (_) => PlatformException(code: 'x');
    final e = await MeshBridge().loraInfo();
    expect(e.state, 'off');
    expect(e.seen, isEmpty);
    expect(e.scannedAt, 0);
  });

  test('lora neighbor is a bridge-like relay and gets no hello', () async {
    ct.nodes.clear();
    final a = await ct.user('Alice');
    final radio = ct.FakeMesh();
    final sent = <String>[];
    a.mesh.sendAppHook = (node, payload, orig) async => sent.add(node);
    a.mesh.emit('neighbor', {
      'node': radio.node,
      'up': true,
      'medium': 'lora',
      'kbps': 1,
      'name': 'Meshtastic_ab12',
    });
    await ct.waitFor(() => a.state.neighbors.length == 1);
    await Future<void>.delayed(const Duration(milliseconds: 300));
    final n = a.state.neighbors.first;
    expect(n.bridge, isTrue);
    expect(n.lora, isTrue);
    expect(n.loraName, 'Meshtastic_ab12');
    expect(n['card'], isNull);
    expect(sent, isEmpty);
  });

  test('ack over lora marks the contact as reachable via lora', () async {
    ct.nodes.clear();
    final a = await ct.user('Alice');
    final b = await ct.user('Bob');
    await a.core.addContactFromLink(b.link);
    expect(a.contact(b.id)!.loraAt, 0);
    a.mesh.emit('loraReach', {'dest': 'ff' * 16});
    expect(a.contact(b.id)!.loraAt, 0);
    a.mesh.emit('loraReach', {'dest': a.core.nodeOf(b.id)});
    await ct.waitFor(() => a.contact(b.id)!.loraAt > 0 ? true : null);
  });

  test('commands send arguments', () async {
    final b = MeshBridge();
    await b.loraConnect('a');
    await b.loraDisconnect();
    await b.loraAuto(false);
    expect(calls.map((c) => c.method), [
      'loraConnect',
      'loraDisconnect',
      'loraAuto',
    ]);
    expect(calls[0].arguments, {'id': 'a'});
    expect(calls[2].arguments, {'enabled': false});
  });

  test('lora-only toggle round-trips on DevMesh', () async {
    final m = DevMesh.memory(DevHub());
    expect(await m.loraOnly(), isFalse);
    await m.setLoraOnly(true);
    expect(await m.loraOnly(), isTrue);
    await m.setLoraOnly(false);
    expect(await m.loraOnly(), isFalse);
  });

  test('DevMesh lora flow', () async {
    final m = DevMesh.memory(DevHub());
    final events = <Map<String, Object?>>[];
    m.on('lora', events.add);
    expect((await m.loraStatus()).state, 'off');
    final radios = await m.loraScan();
    expect(radios.single.name, 'Meshtastic_dev');
    await m.loraConnect(radios.single.id);
    var s = await m.loraStatus();
    expect(s.state, 'connected');
    expect(s.own, isTrue);
    expect(s.hopLimit, 5);
    await m.loraAuto(false);
    s = await m.loraStatus();
    expect(s.auto, isFalse);
    expect(s.state, 'connected');
    await m.loraDisconnect();
    s = await m.loraStatus();
    expect(s.state, 'off');
    expect(s.auto, isFalse);
    expect(events.length, 4);
    expect(events.first['nearby'], 1);
    expect(events[1]['state'], 'connected');
  });
}
