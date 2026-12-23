import 'dart:convert';
import 'dart:ffi' show Abi;
import 'dart:io';
import 'dart:typed_data';

import 'package:crypto/crypto.dart';
import 'package:dio/dio.dart';
import 'package:fl_clash/common/constant.dart';
import 'package:fl_clash/common/release_asset.dart';
import 'package:fl_clash/common/release_version.dart';
import 'package:fl_clash/common/request.dart';
import 'package:fl_clash/enum/enum.dart';
import 'package:flutter_test/flutter_test.dart';

class _UrlAdapter implements HttpClientAdapter {
  _UrlAdapter(this.byUrl);

  final Map<String, ResponseBody Function()> byUrl;

  @override
  Future<ResponseBody> fetch(
    RequestOptions options,
    Stream<Uint8List>? requestStream,
    Future<void>? cancelFuture,
  ) async {
    final answer = byUrl['${options.uri.host}${options.uri.path}'];
    return answer == null ? ResponseBody.fromString('', 404) : answer();
  }

  @override
  void close({bool force = false}) {}
}

ReleaseVersion _v(String tag) => ReleaseVersion.tryParse(tag)!;

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test('repository points at RyderSoul/FlClash', () {
    expect(repository, 'RyderSoul/FlClash');
  });

  group('custom ReleaseVersion', () {
    test('recognizes custom stable and pre tags', () {
      expect(_v('v0.9.7-custom.1').isCustom, isTrue);
      expect(_v('v0.9.7-custom.1').isStableCustom, isTrue);
      expect(_v('v0.9.6-pre.2-custom.1').isCustom, isTrue);
      expect(_v('v0.9.6-pre.2-custom.1').isStableCustom, isFalse);
      for (final tag in [
        'v0.9.12',
        '0.9.12',
        'v0.9.7-pre.1',
        'v0.9.5-rs.2.1-custom.1',
        'v0.9.7-custom',
      ]) {
        expect(_v(tag).isCustom, isFalse, reason: tag);
      }
    });

    test('orders custom tags by upstream base then custom revision', () {
      final ordered = [
        'v0.9.6-pre.2-custom.1',
        'v0.9.6',
        'v0.9.6-custom.1',
        'v0.9.6-custom.2',
        'v0.9.6-custom.10',
        'v0.9.7-pre.1-custom.1',
        'v0.9.7-pre.2-custom.1',
        'v0.9.7',
        'v0.9.7-custom.1',
        'v0.9.7-custom.2',
      ];
      final shuffled = [...ordered.reversed];
      shuffled.sort((a, b) => _v(a).compareTo(_v(b)));
      expect(shuffled, ordered);
    });

    test('filters custom releases by channel', () {
      const tags = [
        '0.9.12',
        'v0.9.5-rs.2.1-custom.1',
        'v0.9.6-pre.2-custom.1',
        'v0.9.6-custom.2',
        'v0.9.7-pre.1-custom.1',
        'v0.9.7-custom.1',
      ];

      expect(customReleaseTagsNewestFirst(tags, stableOnly: true), [
        'v0.9.7-custom.1',
        'v0.9.6-custom.2',
      ]);
      expect(customReleaseTagsNewestFirst(tags), [
        'v0.9.7-custom.1',
        'v0.9.7-pre.1-custom.1',
        'v0.9.6-custom.2',
        'v0.9.6-pre.2-custom.1',
      ]);
    });
  });

  group('custom release assets', () {
    test('names Concord arm64 APK and SHA256SUMS for custom tags', () {
      final asset = selfUpdateAssetFor(Abi.androidArm64, replaceable: false)!;

      expect(namesReleaseFiles('v0.9.7-custom.1'), isTrue);
      expect(namesReleaseFiles('v0.9.6-pre.2-custom.1'), isTrue);
      expect(
        updateAssetName('v0.9.7-custom.1', asset),
        'Concord-0.9.7-custom.1-android-arm64-v8a.apk',
      );
      expect(updateChecksumsName('v0.9.7-custom.1'), 'SHA256SUMS');
    });

    test('matches checksum lines with or without a leading ./', () {
      const digest =
          'ff6a953c0f5c12e6bdc97b49428b565b64c4a62d85e50081823ba297407529b1';
      const apk = 'Concord-0.9.7-custom.1-android-arm64-v8a.apk';

      expect(releaseChecksum('$digest  $apk\n', apk), digest);
      expect(releaseChecksum('$digest  ./$apk\n', apk), digest);
    });
  });

  group('custom checkForUpdate and downloadVerifiedRelease', () {
    ResponseBody jsonBody(Object body, [int status = 200]) =>
        ResponseBody.fromString(
          jsonEncode(body),
          status,
          headers: {
            Headers.contentTypeHeader: [Headers.jsonContentType],
          },
        );

    Map<String, Object> releaseOf(
      String tag, {
      List<String> assets = const ['SHA256SUMS'],
    }) => {
      'tag_name': tag,
      'draft': false,
      'body': 'notes for $tag',
      'assets': [
        for (final name in assets) {'name': name},
      ],
    };

    const api = 'api.github.com/repos/$repository/releases';
    const feed = 'github.com/$repository/releases.atom';

    test(
      'ignores older non-custom Latest releases and finds custom updates',
      () async {
        final client = Request()
          ..dio.httpClientAdapter = _UrlAdapter({
            api: () => jsonBody([
              releaseOf('0.9.12'),
              releaseOf('v0.9.8-pre.1-custom.1'),
              releaseOf('v0.9.7-custom.2'),
              releaseOf('v0.9.7-custom.1'),
            ]),
          });

        final stable = await client.checkForUpdate(
          UpdateChannel.stable,
          installedVersion: '0.9.7',
          builtTag: 'v0.9.7-custom.1',
        );
        expect(stable?['tag_name'], 'v0.9.7-custom.2');

        final pre = await client.checkForUpdate(
          UpdateChannel.pre,
          installedVersion: '0.9.7',
          builtTag: 'v0.9.7-custom.1',
        );
        expect(pre?['tag_name'], 'v0.9.8-pre.1-custom.1');

        final current = await client.checkForUpdate(
          UpdateChannel.stable,
          installedVersion: '0.9.7',
          builtTag: 'v0.9.7-custom.2',
        );
        expect(current, isNull);
      },
    );

    test('falls back to the Atom feed for custom builds', () async {
      const atom =
          '''
<feed xmlns="http://www.w3.org/2005/Atom">
  <entry><link rel="alternate" href="https://github.com/$repository/releases/tag/0.9.12"/></entry>
  <entry><link rel="alternate" href="https://github.com/$repository/releases/tag/v0.9.7-custom.2"/></entry>
</feed>
''';
      final client = Request()
        ..dio.httpClientAdapter = _UrlAdapter({
          api: () => jsonBody({'message': 'rate limited'}, 403),
          feed: () => ResponseBody.fromString(atom, 200),
          'github.com/$repository/releases/download/v0.9.7-custom.2/SHA256SUMS':
              () => ResponseBody.fromString('', 302),
        });

      final release = await client.checkForUpdate(
        UpdateChannel.stable,
        installedVersion: '0.9.7',
        builtTag: 'v0.9.7-custom.1',
      );
      expect(release, {'tag_name': 'v0.9.7-custom.2'});
    });

    test('verifies and downloads Concord custom APK from SHA256SUMS', () async {
      final dir = await Directory.systemTemp.createTemp('concord_update');
      addTearDown(() => dir.delete(recursive: true));
      const tag = 'v0.9.7-custom.2';
      const apk = 'Concord-0.9.7-custom.2-android-arm64-v8a.apk';
      final bytes = utf8.encode('signed-concord-apk');
      final digest = sha256.convert(bytes).toString();
      final client = Request()
        ..releaseDio.httpClientAdapter = _UrlAdapter({
          'github.com/$repository/releases/download/$tag/SHA256SUMS': () =>
              ResponseBody.fromString('$digest  ./$apk\n', 200),
          'github.com/$repository/releases/download/$tag/$apk': () =>
              ResponseBody.fromBytes(bytes, 200),
        });

      final saved = await client.downloadVerifiedRelease(
        tag: tag,
        name: apk,
        directory: dir.path,
      );
      expect(await File(saved).readAsBytes(), bytes);
    });
  });
}
