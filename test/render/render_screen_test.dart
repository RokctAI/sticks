// Temporary, on this branch only (queue item 298): the real Sticks chat with the regular work card, sample content.
import 'dart:convert';
import 'dart:io';
import 'dart:ui' as ui;

import 'package:agent_sdk/sticks.dart';
import 'package:agent_sdk/src/sticks/domain/routine_offer.dart';
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'load_package_fonts.dart';
import 'routine_offer_unit.dart' as unit;

final Directory _fixtures = () {
  for (final root in ['assets/demo/sticks', '.rokct/cache']) {
    final d = Directory(root);
    if (!d.existsSync()) continue;
    if (File('${d.path}/api.sticks.list_sticks.json').existsSync()) return d;
    for (final f in d.listSync(recursive: true, followLinks: false)) {
      if (f.path.endsWith('demo/sticks/api.sticks.list_sticks.json')) return f.parent;
    }
  }
  throw StateError('No Sticks demo fixtures');
}();

dynamic _time(dynamic v) {
  if (v is Map) return v.map((k, x) => MapEntry(k, _time(x)));
  if (v is List) return [for (final x in v) _time(x)];
  if (v is String && v.startsWith(r'$now_iso')) {
    final m = RegExp(r'([+-])(\d+)([mhdw])').firstMatch(v);
    var t = DateTime.now().toUtc();
    if (m != null) {
      final n = int.parse(m.group(2)!) * (m.group(1) == '-' ? -1 : 1);
      t = t.add(switch (m.group(3)) { 'm' => Duration(minutes: n), 'h' => Duration(hours: n), 'w' => Duration(days: 7 * n), _ => Duration(days: n) });
    }
    return t.toIso8601String();
  }
  return v;
}

Future<dynamic> _call(String cmd, Map<String, dynamic> payload) async {
  dynamic v = jsonDecode(File('${_fixtures.path}/$cmd.json').readAsStringSync());
  if (v is Map && v.containsKey(r'$demo_select')) {
    final sel = v[r'$demo_select'] as Map;
    v = (sel['cases'] as Map)[payload[(sel['by'] as String).split('.').last]?.toString()] ?? sel['default'];
  }
  return _time(v);
}

const _who = 'thandi@acme.rokct.ai';

class _Data extends StickRepository {
  _Data(super.call);
  @override
  bool get inboxIsChat => true;
  @override
  Future<StickConfirm?> confirm(String stickId) async => null;
  @override
  Future<List<StickMessage>> inbox(String forWho, {bool unreadOnly = false}) async => [
        StickMessage(id: 'r1', fromId: 'owner', toId: forWho, kind: MessageKind.ask, body: 'I am connecting Gmail now', status: MessageStatus.delivered, sentAt: DateTime.now().subtract(const Duration(minutes: 6))),
        StickMessage(id: 'r2', fromId: forWho, toId: 'owner', kind: MessageKind.note, body: 'Gmail is connected. My offer of regular work follows on a card, for you to say yes or not now.', status: MessageStatus.delivered, sentAt: DateTime.now().subtract(const Duration(minutes: 1))),
      ];
}

class _Extras extends StickExtrasRepository implements RoutineOfferSource {
  _Extras(super.call, this.offer);
  final RoutineOffer offer;
  @override
  Future<RoutineOffer?> routineOffer(String stickId) async => stickId == _who ? offer : null;
  @override
  Future<void> answerRoutineOffer(String id, Set<int> start) async {}
}

const _enquiries = RoutineJob(name: 'Client enquiries', weekdays: [1, 2, 3, 4, 5], time: '09:00', what: 'I go through new client emails and draft a reply to each one for your yes.');
const _recap = RoutineJob(name: 'Friday follow-ups', weekdays: [5], time: '15:00', what: 'I list the clients who have not answered us this week and draft a short reminder for each.');

Future<void> _go(WidgetTester t) async {
  for (var i = 0; i < 12; i++) {
    await t.pump(const Duration(milliseconds: 300));
  }
}

final _shotKey = GlobalKey();

Future<void> _shot(WidgetTester t, String name) async {
  await t.runAsync(() async {
    final img = await (_shotKey.currentContext!.findRenderObject()! as RenderRepaintBoundary).toImage(pixelRatio: 3);
    final bytes = await img.toByteData(format: ui.ImageByteFormat.png);
    Directory('out').createSync(recursive: true);
    File('out/$name.png').writeAsBytesSync(bytes!.buffer.asUint8List());
    File('out/$name.json').writeAsStringSync(jsonEncode({
      'variant': name,
      'logicalWidth': 390,
      'logicalHeight': 844,
      'devicePixelRatio': 3,
      'quality': {'spinners': 0, 'shimmers': 0, 'blockGlyphTexts': 0},
      'elements': <Object>[],
    }));
  });
}

Future<void> _openChat(WidgetTester t, RoutineOffer offer) async {
  t.view.physicalSize = const Size(1170, 2532);
  t.view.devicePixelRatio = 3;
  addTearDown(t.view.reset);
  await t.runAsync(() async {
    final f = FontLoader('Roboto');
    for (final w in ['Regular', 'Medium', 'Bold']) {
      f.addFont(Future.value(ByteData.view(File('${Platform.environment['FLUTTER_ROOT']}/bin/cache/artifacts/material_fonts/Roboto-$w.ttf').readAsBytesSync().buffer)));
    }
    await f.load();
    await loadPackageFonts();
  });
  await t.pumpWidget(RepaintBoundary(
      key: _shotKey,
      child: SticksApp(data: _Data(_call), extras: _Extras(_call, offer), themeMode: ThemeMode.light, prefs: SticksPrefs.memory())));
  await _go(t);
  final skip = find.text('Skip guide');
  if (skip.evaluate().isNotEmpty) {
    await t.tap(skip);
    await _go(t);
  }
  t.state<NavigatorState>(find.byType(Navigator).first).pushNamed(SticksRoutes.inbox, arguments: _who);
  await _go(t);
}

void main() {
  // The card's own tests (agent `sticks_routine_offer_test.dart`), run here because this is where Flutter is.
  unit.main();
  testWidgets('two jobs, then one unticked', (t) async {
    await _openChat(t, const RoutineOffer(id: 'o1', stickId: _who, app: 'Gmail', jobs: [_enquiries, _recap]));
    await _shot(t, 'offer_two_light');
    await t.tap(find.byKey(const ValueKey('sticks.chat.regular.job.1')));
    await _go(t);
    await _shot(t, 'offer_one_off_light');
    await t.pumpWidget(const SizedBox());
    await t.pump(const Duration(seconds: 30));
  });
  testWidgets('one job', (t) async {
    await _openChat(t, const RoutineOffer(id: 'o2', stickId: _who, app: 'Gmail', jobs: [_enquiries]));
    await _shot(t, 'offer_single_light');
    await t.pumpWidget(const SizedBox());
    await t.pump(const Duration(seconds: 30));
  });
}
