import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:receive_sharing_intent/receive_sharing_intent.dart';

void main() {
  test('the Dart shared files folder name matches the Android plugin one', () {
    final kotlin = File(
      'android/src/main/kotlin/com/kasem/receive_sharing_intent/FileDirectory.kt',
    ).readAsStringSync();
    final match = RegExp(r'const val SHARED_FILES_FOLDER = "([^"]+)"').firstMatch(kotlin);

    expect(match, isNotNull, reason: 'SHARED_FILES_FOLDER not found in FileDirectory.kt');
    expect(ReceiveSharingIntent.androidSharedFilesFolder, match!.group(1));
  });
}
