package com.example.wearancs.ble

import java.util.UUID

/**
 * Các UUID chuẩn theo đặc tả Apple ANCS, Apple Battery Service (BAS), Apple Media Service (AMS),
 * cùng GATT Health & Battery Service để báo % pin đồng hồ và dữ liệu sức khỏe lên iPhone.
 */
object AncsUuids {
    // Apple Notification Center Service (ANCS)
    val ANCS_SERVICE: UUID = UUID.fromString("7905F431-B5CE-4E99-A40F-4B1E122D00D0")
    val NOTIFICATION_SOURCE: UUID = UUID.fromString("9FBF120D-6301-42D9-8C58-25E699A21DBD")
    val CONTROL_POINT: UUID = UUID.fromString("69D1D8F3-45E1-49A8-9821-9BBDFDAAD9D9")
    val DATA_SOURCE: UUID = UUID.fromString("22EAC6E9-24D6-4BB5-BE44-B36ACE7C7BFB")

    // Standard GATT Battery Service (iPhone Battery & Watch Battery Level)
    val BATTERY_SERVICE: UUID = UUID.fromString("0000180F-0000-1000-8000-00805F9B34FB")
    val BATTERY_LEVEL: UUID = UUID.fromString("00002A19-0000-1000-8000-00805F9B34FB")

    // Standard Heart Rate Service (Watch -> iPhone Health Sync)
    val HEART_RATE_SERVICE: UUID = UUID.fromString("0000180D-0000-1000-8000-00805F9B34FB")
    val HEART_RATE_MEASUREMENT: UUID = UUID.fromString("00002A37-0000-1000-8000-00805F9B34FB")

    // Standard Fitness / Step Count Service (Watch -> iPhone Health Sync)
    val FITNESS_SERVICE: UUID = UUID.fromString("0000181D-0000-1000-8000-00805F9B34FB")
    val STEP_COUNT_MEASUREMENT: UUID = UUID.fromString("00002ACE-0000-1000-8000-00805F9B34FB")

    // Apple Media Service (AMS)
    val AMS_SERVICE: UUID = UUID.fromString("89D3502B-0F36-433A-8EF4-C502AD55F8DC")
    val AMS_REMOTE_COMMAND: UUID = UUID.fromString("9B3C81D8-57B1-4A8A-B8DF-0E56F7CA51C2")
    val AMS_ENTITY_UPDATE: UUID = UUID.fromString("2F7CABCE-808D-411F-9A0C-BB92BA96C102")
    val AMS_ENTITY_ATTRIBUTE: UUID = UUID.fromString("C6B2F38C-23AB-46D8-A6AB-A3A870BBD5D7")

    // Client Characteristic Configuration Descriptor
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
}
