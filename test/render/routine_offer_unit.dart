import 'package:agent_sdk/src/sticks/domain/routine_offer.dart';
import 'package:agent_sdk/src/sticks/presentation/routine_offer_card.dart';
import 'package:agent_sdk/src/sticks/presentation/screens/more_screens.dart' show scheduleWords;
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

const _enquiries = {'name': 'Client enquiries', 'days': ['mon', 'tue', 'wed', 'thu', 'fri'], 'time': '09:00', 'what': 'I draft replies to new client emails.'};
const _recap = {'name': 'Weekly recap', 'days': ['fri'], 'time': '15:00', 'what': 'I list the clients still waiting.'};
const _map = {'id': 'o1', 'botId': 'b1', 'app': 'gmail', 'label': 'Gmail', 'jobs': [_enquiries, _recap]};

void main() {
  test('reads the server offer; one that does not read whole is no offer', () {
    final o = RoutineOffer.fromMap(_map)!;
    expect(o.app, 'Gmail');
    expect(o.jobs.map((j) => j.weekdays), [
      [1, 2, 3, 4, 5],
      [5],
    ]);
    expect(RoutineOffer.fromMap(null), isNull);
    expect(RoutineOffer.fromMap({..._map, 'jobs': []}), isNull);
    // The owner answers by a job's place, so none is left out on its own.
    expect(RoutineOffer.fromMap({
      ..._map,
      'jobs': [
        {..._recap, 'days': ['someday']},
        _enquiries,
      ],
    }), isNull);
  });

  test('says when in plain words, on the card and on the Routines screen', () {
    expect(routineDaysWords([1, 2, 3, 4, 5], '09:00'), 'Every weekday at 09:00');
    expect(routineDaysWords([1, 2, 3, 4, 5, 6, 7], '08:30'), 'Every day at 08:30');
    expect(routineDaysWords([5], '15:00'), 'Every Friday at 15:00');
    expect(scheduleWords('5 14 * * 0,4'), 'Every Thursday, Sunday at 14:05');
  });

  testWidgets('every job starts ticked; Start sends the ticked ones and Not now sends none', (t) async {
    final got = <Set<int>>[];
    await t.pumpWidget(MaterialApp(
        home: Scaffold(
            body: RoutineOfferCard(offer: RoutineOffer.fromMap(_map)!, stickName: 'Thandi', onAnswer: got.add))));
    expect(find.text('Gmail is connected. Should Thandi do this regularly?'), findsOneWidget);
    expect(find.text('I draft replies to new client emails.'), findsOneWidget);
    await t.tap(find.byKey(const ValueKey('sticks.chat.regular.start')));
    await t.tap(find.byKey(const ValueKey('sticks.chat.regular.job.1')));
    await t.pump();
    await t.tap(find.byKey(const ValueKey('sticks.chat.regular.start')));
    await t.tap(find.byKey(const ValueKey('sticks.chat.regular.job.0')));
    await t.pump();
    // With nothing ticked there is nothing to start.
    await t.tap(find.byKey(const ValueKey('sticks.chat.regular.start')));
    await t.tap(find.byKey(const ValueKey('sticks.chat.regular.not_now')));
    expect(got, [
      {0, 1},
      {0},
      <int>{},
    ]);
  });

  testWidgets('on a short screen both answers stay in view and only the jobs scroll', (t) async {
    await t.pumpWidget(MaterialApp(
        home: Scaffold(
            body: Align(
                alignment: Alignment.topCenter,
                child: SizedBox(
                    width: 360,
                    height: 300,
                    child: RoutineOfferCard(offer: RoutineOffer.fromMap(_map)!, stickName: 'Thandi', onAnswer: (_) {}))))));
    expect(t.takeException(), isNull);
    expect(t.getBottomLeft(find.byKey(const ValueKey('sticks.chat.regular.not_now'))).dy, lessThan(300));
  });
}
