import 'dart:convert';

import 'package:fl_clash/models/models.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  test('showHiddenGroups defaults to false and round-trips through JSON', () {
    const props = ProxiesStyleProps();
    expect(props.showHiddenGroups, isFalse);
    expect(ProxiesStyleProps.fromJson(const {}).showHiddenGroups, isFalse);

    final encoded = json.encode(
      const ProxiesStyleProps(showHiddenGroups: true).toJson(),
    );
    final restored = ProxiesStyleProps.fromJson(
      json.decode(encoded) as Map<String, Object?>,
    );
    expect(restored.showHiddenGroups, isTrue);
  });
}
