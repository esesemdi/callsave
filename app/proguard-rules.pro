# Keep the accessibility service and activity names the system looks up from the manifest
# (R8 keeps manifest classes automatically; these lines are just belt and braces).
-keep class com.esesemdi.callsave.CallRecorderService { *; }
-keep class com.esesemdi.callsave.MainActivity { *; }
