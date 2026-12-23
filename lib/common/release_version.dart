// tool/publish.dart imports this on the plain Dart VM.

/// `+M` rebuilds a prerelease after a fix: it only breaks a precedence tie, so
/// `-pre.3` is offered `-pre.3+1` and nothing ranks it above `-pre.4`.
final class ReleaseVersion implements Comparable<ReleaseVersion> {
  const ReleaseVersion(
    this.major,
    this.minor,
    this.patch, {
    this.prerelease = const [],
    this.build = 0,
  });

  final int major;
  final int minor;
  final int patch;
  final List<String> prerelease;
  final int build;

  static final _pattern = RegExp(
    r'^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?(?:\+(\d+))?$',
  );

  static ReleaseVersion? tryParse(String tag) {
    final match = _pattern.firstMatch(tag.trim());
    if (match == null) return null;
    return ReleaseVersion(
      int.parse(match[1]!),
      int.parse(match[2]!),
      int.parse(match[3]!),
      prerelease: match[4]?.split('.') ?? const [],
      build: match[5] == null ? 0 : int.parse(match[5]!),
    );
  }

  bool get isPrerelease => prerelease.isNotEmpty;

  bool get isStableCustom => switch (prerelease) {
    ['custom', final number] => _numeric.hasMatch(number),
    _ => false,
  };

  bool get isCustom =>
      isStableCustom ||
      switch (prerelease) {
        ['pre', final preCustom, final number] =>
          _preCustom.hasMatch(preCustom) && _numeric.hasMatch(number),
        _ => false,
      };

  List<String> get _basePrerelease => switch (prerelease) {
    ['custom', final number] when _numeric.hasMatch(number) => const [],
    ['pre', final preCustom, final number]
        when _preCustom.hasMatch(preCustom) && _numeric.hasMatch(number) =>
      ['pre', preCustom.substring(0, preCustom.length - '-custom'.length)],
    _ => prerelease,
  };

  BigInt? get _customRevision =>
      isCustom ? BigInt.parse(prerelease.last) : null;

  /// The `-rs.N` tags of the Concord preview stay on GitHub, and semver ranks
  /// them above `-pre.N`, so only the forms the release workflow tags count.
  bool get isPublished => switch (prerelease) {
    [] => build == 0,
    ['pre', final number] => _numeric.hasMatch(number),
    _ => false,
  };

  @override
  int compareTo(ReleaseVersion other) {
    final core = comparePrecedence(other);
    return core != 0 ? core : build.compareTo(other.build);
  }

  int comparePrecedence(ReleaseVersion other) {
    for (final (a, b) in [
      (major, other.major),
      (minor, other.minor),
      (patch, other.patch),
    ]) {
      if (a != b) return a.compareTo(b);
    }
    final selfPre = _basePrerelease;
    final otherPre = other._basePrerelease;
    if (selfPre.isEmpty || otherPre.isEmpty) {
      final order = otherPre.length.sign - selfPre.length.sign;
      if (order != 0) return order;
    } else {
      for (var i = 0; i < selfPre.length && i < otherPre.length; i++) {
        final order = _compareIdentifier(selfPre[i], otherPre[i]);
        if (order != 0) return order;
      }
      final order = selfPre.length.compareTo(otherPre.length);
      if (order != 0) return order;
    }
    return switch ((_customRevision, other._customRevision)) {
      (null, null) => 0,
      (null, _?) => -1,
      (_?, null) => 1,
      (final a?, final b?) => a.compareTo(b),
    };
  }

  bool operator >(ReleaseVersion other) => compareTo(other) > 0;

  bool operator <(ReleaseVersion other) => compareTo(other) < 0;

  @override
  String toString() {
    final pre = prerelease.isEmpty ? '' : '-${prerelease.join('.')}';
    final rebuild = build == 0 ? '' : '+$build';
    return 'v$major.$minor.$patch$pre$rebuild';
  }
}

final _numeric = RegExp(r'^\d+$');
final _preCustom = RegExp(r'^\d+-custom$');

int _compareIdentifier(String a, String b) {
  final numberA = _numeric.hasMatch(a) ? BigInt.parse(a) : null;
  final numberB = _numeric.hasMatch(b) ? BigInt.parse(b) : null;
  return switch ((numberA, numberB)) {
    (final x?, final y?) => x.compareTo(y),
    (_?, null) => -1,
    (null, _?) => 1,
    _ => a.compareTo(b),
  };
}

List<String> releaseTagsNewestFirst(Iterable<String> tags) {
  final versions = [
    for (final tag in tags)
      if (ReleaseVersion.tryParse(tag) case final version?
          when version.isPublished)
        (tag: tag, version: version),
  ]..sort((a, b) => b.version.compareTo(a.version));
  return [for (final entry in versions) entry.tag];
}

List<String> customReleaseTagsNewestFirst(
  Iterable<String> tags, {
  bool stableOnly = false,
}) {
  final versions = [
    for (final tag in tags)
      if (ReleaseVersion.tryParse(tag) case final version?
          when version.isCustom && (!stableOnly || version.isStableCustom))
        (tag: tag, version: version),
  ]..sort((a, b) => b.version.compareTo(a.version));
  return [for (final entry in versions) entry.tag];
}
