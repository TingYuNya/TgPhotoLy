package com.local.tgphotosync;

import android.app.Service;

/** 保持 Android 8 的安装兼容，并处理 Android 15 的前台同步时限回调。 */
public abstract class BackupForegroundService extends Service {
    // 两参数回调在 API 35 加入。保持与平台一致的签名，项目仍可用 SDK 34 编译。
    public final void onTimeout(int startId, int foregroundServiceType) {
        onDataSyncTimeout();
        BackupResumeReminder.schedule(this);
    }

    protected abstract void onDataSyncTimeout();
}
