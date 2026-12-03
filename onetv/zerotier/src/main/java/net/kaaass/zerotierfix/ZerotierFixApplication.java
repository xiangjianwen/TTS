package net.kaaass.zerotierfix;

import android.util.Log;

import androidx.multidex.MultiDexApplication;

import net.kaaass.zerotierfix.model.DaoMaster;
import net.kaaass.zerotierfix.model.DaoSession;
import net.kaaass.zerotierfix.model.ZTOpenHelper;
import net.kaaass.zerotierfix.util.ThemeModeHelper;

/**
 * 主程序入口
 *
 * @author kaaass
 */
public class ZerotierFixApplication extends MultiDexApplication {
    private DaoSession mDaoSession;

    public void onCreate() {
        super.onCreate();
        ThemeModeHelper.applyThemeMode(this);
        Log.i("Application", "Starting Application");
        // 创建 DAO 会话（失败时不阻断宿主应用启动）
        try {
            this.mDaoSession = new DaoMaster(
                    new ZTOpenHelper(this, "ztfixdb", null)
                            .getWritableDatabase()
            ).newSession();
        } catch (Throwable e) {
            Log.e("Application", "Failed to init ZeroTier database", e);
        }
    }

    public DaoSession getDaoSession() {
        return this.mDaoSession;
    }
}
