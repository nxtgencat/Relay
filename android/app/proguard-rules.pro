# Relay release R8 rules (M6 Task 2).
#
# Minimal by design: Room3, OkHttp, WorkManager, CameraX and Compose ship
# consumer ProGuard rules in their AARs, so they need no keeps here. Add a
# rule only when a release assemble / emulator install-launch proves one
# needed, and note the failure it fixed next to the rule.
# (Started from the template's comment-only file; no Room/OkHttp rule was
# needed for the first green release assemble + emulator launch.)

# --- kotlinx.serialization -------------------------------------------------
# Why: phone<->server DTOs in :core/:connection are @Serializable and are
# (de)serialized via reified encodeToString/decodeFromString<T>, which
# resolves <Dto>.serializer() and the generated <Dto>$$serializer classes.
# R8 must not strip or rename those entry points or wire decode breaks at
# runtime. Standard keep block per the kotlinx.serialization docs.
-keepattributes Signature, InnerClasses, EnclosingMethod
-keepattributes RuntimeVisibleAnnotations, AnnotationDefault
-keep,includedescriptorclasses class app.relay.sms.**$$serializer { *; }
-keepclassmembers class app.relay.sms.**$Companion {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class app.relay.sms.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# SubscriptionRefSerializer (core.ClaimedMessageKt): custom KSerializer
# referenced from @Serializable(with = ...) on ClaimedMessage.subscriptionRef.
# The generated serializer holds it by compile-time reference, so R8 rewrites
# the reference consistently; no keep needed (kept out intentionally, same
# minimal-rules policy as above).
