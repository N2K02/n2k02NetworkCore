-keep class dev.n2k02.networkcore.RustCore { *; }

-keep class dev.n2k02.networkcore.NativeTransferBridge { *; }

-keep class dev.n2k02.networkcore.NativeTlsBridge { *; }
-keepclassmembers class dev.n2k02.networkcore.NativeHttpsSession { public boolean permitted(); }
-keep, includedescriptorclasses class org.rustls.platformverifier.** { *; }

-keep class dev.n2k02.networkcore.MeasurementNative { *; }

-keep class dev.n2k02.networkcore.ArnePassiveNative { *; }
