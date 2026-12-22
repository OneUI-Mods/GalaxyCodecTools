-optimizationpasses 5
-allowaccessmodification
-repackageclasses 'o'

# Vector から名前で読み込むエントリーと更新時のコールバック
-keep class net.ryuya_dev.galaxycodectools.HookEntry {
    public <init>();
    public void onModuleLoaded(io.github.libxposed.api.XposedModuleInterface$ModuleLoadedParam);
    public void onPackageReady(io.github.libxposed.api.XposedModuleInterface$PackageReadyParam);
    public void onSystemServerStarting(io.github.libxposed.api.XposedModuleInterface$SystemServerStartingParam);
    public boolean onHotReloading(io.github.libxposed.api.XposedModuleInterface$HotReloadingParam);
    public void onHotReloaded(io.github.libxposed.api.XposedModuleInterface$HotReloadedParam);
}

# 別の PathClassLoader から反射で呼ぶ静的メソッドと JNI の接続先
-keep class net.ryuya_dev.galaxycodectools.nativebridge.NativeBindings {
    public static *;
    native <methods>;
}

# マニフェストから生成されるコンポーネント
-keep class androidx.core.content.FileProvider { public <init>(); }
# API 35 専用の参照が API 34 用の呼び出し側にインライン化されるのを防ぐ。
-keep,allowobfuscation class net.ryuya_dev.galaxycodectools.CodecApi35 { *; }
-keep class net.ryuya_dev.galaxycodectools.ConfigProvider { public <init>(); }
-keep class net.ryuya_dev.galaxycodectools.ModuleApplication { public <init>(); }
-keep class net.ryuya_dev.galaxycodectools.MainActivity { public <init>(); }
-keep class net.ryuya_dev.galaxycodectools.LicensesActivity { public <init>(); }

-keepclasseswithmembers,includedescriptorclasses class org.luckypray.dexkit.** {
    native <methods>;
}
-dontwarn io.github.libxposed.**
-dontwarn org.luckypray.dexkit.**
