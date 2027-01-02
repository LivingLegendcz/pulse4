-keepclassmembers class * { @kotlinx.serialization.Serializable *; }
-keep class net.zetetic.database.** { *; }

# Knihovna Polaru čte přes Gson (2.10 bez vlastních pravidel) soubor s tím, co které hodinky umějí. Bez nich by v release
# přišla o pole a hodinky by se tvářily, že data nevydávají.
-keepattributes Signature,*Annotation*
-keep class com.polar.androidcommunications.api.ble.model.polar.BlePolarDeviceCapabilitiesUtility$* { *; }
-keepclassmembers class * extends com.polar.androidcommunications.api.ble.model.gatt.BleGattBase { <init>(...); }
-keep,allowobfuscation class com.google.gson.reflect.TypeToken
-keep,allowobfuscation class * extends com.google.gson.reflect.TypeToken

# Release: vyřadit přímá volání Log.v/d/i/w (např. ze třetích stran), aby neunikaly PII do logcatu;
# PLog.w se v release směruje v Pulse4App přes Log.e("[WARN] ...") s redigovanou zprávou (NEW-10).
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
}
