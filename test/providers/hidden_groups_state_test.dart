import 'package:fl_clash/common/app_ports.dart';
import 'package:fl_clash/enum/enum.dart';
import 'package:fl_clash/models/models.dart';
import 'package:fl_clash/providers/providers.dart';
import 'package:fl_clash/views/navigation.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';

import '../helpers/test_profiles.dart';

void main() {
  late ProviderContainer container;

  setUp(() {
    navigationPort = navigation;
    addTearDown(() => navigationPort = null);
    container = ProviderContainer(
      overrides: [profilesProvider.overrideWith(TestProfiles.new)],
    );
  });

  tearDown(() => container.dispose());

  test('showHiddenGroups reveals hidden groups across proxy derivations', () {
    final groups = [
      const Group(
        name: 'Visible',
        type: GroupType.Selector,
        now: 'Selected',
        hidden: false,
        all: [Proxy(name: 'Selected', type: 'Direct', now: 'runtime')],
      ),
      const Group(
        name: 'Hidden',
        type: GroupType.Selector,
        hidden: true,
        all: [Proxy(name: 'Hidden node', type: 'ss')],
      ),
      Group(
        name: GroupName.GLOBAL.name,
        type: GroupType.Selector,
        hidden: true,
      ),
    ];
    container.read(groupsProvider.notifier).update((_) => groups);
    container
        .read(patchClashConfigProvider.notifier)
        .update((state) => state.copyWith(mode: Mode.rule));

    container
        .read(proxiesStyleSettingProvider.notifier)
        .update((state) => state.copyWith(showHiddenGroups: true));
    expect(container.read(currentGroupsStateProvider).value, hasLength(3));
    expect(container.read(visibleGroupsStateProvider).value, hasLength(3));
    expect(container.read(proxiesListStateProvider).groups, hasLength(3));
    expect(container.read(proxiesTabStateProvider).groups, hasLength(3));
    expect(
      container.read(filterGroupsStateProvider('Hidden')).value.single.name,
      'Hidden',
    );

    container
        .read(proxiesStyleSettingProvider.notifier)
        .update((state) => state.copyWith(showHiddenGroups: false));
    expect(container.read(proxiesListStateProvider).groups, hasLength(1));
    expect(container.read(proxiesTabStateProvider).groups, hasLength(1));
    expect(container.read(filterGroupsStateProvider('Hidden')).value, isEmpty);
  });

  test('the navigation shows proxies when hidden groups are revealed', () {
    container.read(initProvider.notifier).value = true;
    container
        .read(patchClashConfigProvider.notifier)
        .update((state) => state.copyWith(mode: Mode.rule));
    container
        .read(groupsProvider.notifier)
        .update(
          (_) => const [
            Group(name: 'Hidden', type: GroupType.Selector, hidden: true),
          ],
        );
    final subscription = container.listen(
      navigationItemsStateProvider,
      (_, _) {},
    );
    addTearDown(subscription.close);
    bool listsProxies() => subscription.read().value.any(
      (item) => item.label == PageLabel.proxies && item.modes.isNotEmpty,
    );

    expect(listsProxies(), isFalse);
    container
        .read(proxiesStyleSettingProvider.notifier)
        .update((state) => state.copyWith(showHiddenGroups: true));
    expect(listsProxies(), isTrue);
    container
        .read(proxiesStyleSettingProvider.notifier)
        .update((state) => state.copyWith(showHiddenGroups: false));
    expect(listsProxies(), isFalse);
  });
}
