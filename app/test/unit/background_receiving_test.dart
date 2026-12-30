import 'package:flutter_test/flutter_test.dart';
import 'package:localsend_app/gen/strings.g.dart';
import 'package:localsend_app/pages/settings/background_receiving_page.dart';
import 'package:localsend_app/util/native/background_receiving.dart';

void main() {
  test('receiver status follows the listener even before a network appears', () {
    final labels = t.backgroundReceiving;
    expect(receivingStatus({}), labels.off);
    expect(receivingStatus({'enabled': true}), labels.starting);
    expect(receivingStatus({'enabled': true, 'ready': true}), labels.listening);
  });

  test('ROM guides include sub-brands and a generic fallback', () {
    for (final entry in {
      'Xiaomi Redmi': ReceivingRom.xiaomi,
      'POCO': ReceivingRom.xiaomi,
      'HUAWEI': ReceivingRom.huawei,
      'HONOR': ReceivingRom.huawei,
      'OPPO': ReceivingRom.oppo,
      'OPLUS': ReceivingRom.oppo,
      'OnePlus': ReceivingRom.oppo,
      'realme': ReceivingRom.oppo,
      'vivo iQOO': ReceivingRom.vivo,
      'Meizu': ReceivingRom.meizu,
      'samsung': ReceivingRom.samsung,
      'Google': ReceivingRom.other,
      '': ReceivingRom.other,
    }.entries) {
      expect(ReceivingRom.detect(entry.key), entry.value);
    }
  });

  test('only authenticated, opted-in favorites can bypass background consent for files', () {
    for (var mask = 0; mask < 16; mask++) {
      final autoAccept = BackgroundReceiving.mayAutoAccept(
        message: mask & 1 != 0,
        https: mask & 2 != 0,
        favorite: mask & 4 != 0,
        quickSaveFromFavorites: mask & 8 != 0,
      );
      expect(autoAccept, mask == 14, reason: 'mask = $mask');
    }
  });
}
