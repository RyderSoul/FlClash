import 'dart:async';
import 'dart:convert';

import 'package:fl_clash/common/app_localizations.dart';
import 'package:fl_clash/models/models.dart';
import 'package:fl_clash/plugins/service.dart';
import 'package:fl_clash/providers/actions/setup_run.dart';
import 'package:fl_clash/providers/actions/setup_service.dart';
import 'package:fl_clash/providers/providers.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:mocktail/mocktail.dart';

import '../helpers/test_profiles.dart';

class _MockService extends Mock implements Service {}

const _vpnOptions = VpnOptions(
  enable: true,
  port: 7890,
  ipv6: false,
  dnsHijacking: false,
  accessControlProps: AccessControlProps(),
  allowBypass: false,
  systemProxy: false,
  bypassDomain: [],
);

ServiceObservation _observation({
  required int seq,
  required int owner,
  required bool paused,
  bool wanted = true,
}) {
  return ServiceObservation.fromSnapshot(owner, {
    'seq': seq,
    'intent': seq,
    'wanted': wanted,
    'paused': paused,
    'settled': true,
    'owner': owner,
    if (!paused && wanted) 'run': {'generation': 1, 'serial': seq},
    if (!paused && wanted)
      'actual': {
        'options': json.decode(json.encode(_vpnOptions.toJson())),
        'startedAt': DateTime.utc(2026, 1, 1).millisecondsSinceEpoch,
      },
  });
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  setUpAll(() {
    loadAppLocalizations(const Locale('en'));
    registerFallbackValue(
      const SharedState(
        stopTip: '',
        startTip: '',
        currentProfileName: '',
        stopText: '',
        onlyStatisticsProxy: false,
      ),
    );
  });

  test('native standby pause and resume observations keep run phase in sync '
      'and allow resuming from native pause', () async {
    final observations = StreamController<ServiceObservation>.broadcast();
    final service = _MockService();
    when(() => service.minimumSeen).thenReturn(0);
    when(() => service.observe()).thenAnswer((_) => observations.stream);
    when(() => service.pause(any())).thenReturn((2, Future.value(true)));
    when(() => service.resume(any())).thenReturn((3, Future.value(true)));
    when(() => service.syncState(any())).thenAnswer((_) async => '');
    when(() => service.start(any())).thenAnswer((_) async {});

    late Ref capturedRef;
    final refProvider = Provider<Ref>((ref) {
      capturedRef = ref;
      return ref;
    });
    final container = ProviderContainer(
      overrides: [
        profilesProvider.overrideWith(TestProfiles.new),
        vpnOptionsProvider.overrideWith((_) => Future.value(_vpnOptions)),
        excludeSSIDsProvider.overrideWithValue(const ['Office']),
      ],
    );
    addTearDown(() async {
      await observations.close();
      container.dispose();
    });
    container.read(refProvider);

    final ledger = RunLedger(() => capturedRef);
    final run = RunRequest(phase: DispatchPhase.sent, revision: 1);
    ledger.latest = run;
    final androidRun = AndroidRun(
      ledger,
      capturedRef,
      service,
      resetTraffic: () {},
      dropPendingApply: () {},
    );
    androidRun.observe();
    await pumpEventQueue();

    observations.add(_observation(seq: 1, owner: 1, paused: true));
    await pumpEventQueue();
    expect(run.phase, DispatchPhase.paused);
    expect(container.read(servicePausedProvider), isTrue);

    container.read(currentSSIDProvider.notifier).value = 'Office';
    await androidRun.send(run, policy: true);
    verifyNever(() => service.pause(any()));

    observations.add(_observation(seq: 2, owner: 1, paused: false));
    await pumpEventQueue();
    expect(run.phase, DispatchPhase.sent);
    expect(container.read(servicePausedProvider), isFalse);

    container.read(currentSSIDProvider.notifier).value = 'Home';
    await androidRun.send(run, policy: true);
    verifyNever(() => service.resume(any()));

    observations.add(_observation(seq: 3, owner: 1, paused: true));
    await pumpEventQueue();
    run.phase = DispatchPhase.start;
    await androidRun.send(run, policy: true);
    verify(() => service.resume(1)).called(1);
    verify(() => service.start(3)).called(1);
  });
}
