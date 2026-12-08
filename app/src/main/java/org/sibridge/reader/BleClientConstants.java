package org.sibridge.reader;

/** Protocol constants that unit tests need without touching the Android BLE stack. */
final class BleClientConstants {
    static final int MSG_CARD_MINIMAL = 0x1102;
    static final int MSG_CARD_COMPLETE = 0x1103;
    private BleClientConstants() {}
}
