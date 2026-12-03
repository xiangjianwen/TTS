package net.kaaass.zerotierfix.util;

import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.preference.PreferenceManager;
import android.util.Log;

import net.kaaass.zerotierfix.ZerotierFixApplication;
import net.kaaass.zerotierfix.model.Network;
import net.kaaass.zerotierfix.model.NetworkDao;
import net.kaaass.zerotierfix.service.ZeroTierOneService;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 开机自动恢复 ZeroTier。
 * <p>
 * 电视盒子收到 BOOT_COMPLETED 时网络往往还没连上，ZeroTierOneService 会因“无网络”
 * 直接 stopSelf 放弃，于是重启后开关一直是关闭状态。这里在应用进程里等待网络真正可用，
 * 再带上数据库里“上次激活”的网络 ID 拉起 VPN 服务。
 */
public final class ZeroTierAutostart {
    private static final String TAG = "ZeroTierAutostart";
    private static final long MAX_WAIT_MS = 10 * 60 * 1000L;
    private static final long RETRY_MS = 3000L;
    /** 连续多少次检测到联网才认为网络稳定，避免刚拿到地址就启动失败。 */
    private static final int STABLE_CHECKS = 2;

    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    private ZeroTierAutostart() {
    }

    public static void startWhenReady(Context context) {
        final Context app = context.getApplicationContext();
        boolean enabled = PreferenceManager.getDefaultSharedPreferences(app)
                .getBoolean(Constants.PREF_GENERAL_START_ZEROTIER_ON_BOOT, true);
        if (!enabled) {
            return;
        }
        if (!RUNNING.compareAndSet(false, true)) {
            return;
        }
        Thread worker = new Thread(() -> {
            try {
                long deadline = System.currentTimeMillis() + MAX_WAIT_MS;
                int stable = 0;
                while (System.currentTimeMillis() < deadline) {
                    if (isOnline(app)) {
                        stable++;
                        if (stable >= STABLE_CHECKS) {
                            joinLastActivated(app);
                            return;
                        }
                    } else {
                        stable = 0;
                    }
                    Thread.sleep(RETRY_MS);
                }
                Log.w(TAG, "Network not ready in time, give up autostart");
            } catch (Throwable e) {
                Log.e(TAG, "Autostart failed", e);
            } finally {
                RUNNING.set(false);
            }
        }, "zt-boot-autostart");
        worker.start();
    }

    private static void joinLastActivated(Context context) {
        Long networkId = lastActivatedNetworkId(context);
        if (networkId == null || networkId == 0L) {
            Log.w(TAG, "No last activated network, skip autostart");
            return;
        }
        try {
            Intent intent = new Intent(context, ZeroTierOneService.class);
            intent.putExtra(ZeroTierOneService.ZT1_NETWORK_ID, networkId);
            context.startService(intent);
            Log.i(TAG, "Autostart requested networkId=" + Long.toHexString(networkId));
        } catch (Throwable e) {
            Log.e(TAG, "Failed to start ZeroTier service", e);
        }
    }

    private static boolean isOnline(Context context) {
        try {
            ConnectivityManager manager =
                    (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (manager == null) {
                return false;
            }
            NetworkInfo info = manager.getActiveNetworkInfo();
            return info != null && info.isConnected();
        } catch (Throwable e) {
            return false;
        }
    }

    private static Long lastActivatedNetworkId(Context context) {
        DatabaseUtils.readLock.lock();
        try {
            ZerotierFixApplication app = (ZerotierFixApplication) context.getApplicationContext();
            if (app.getDaoSession() == null) {
                return null;
            }
            app.getDaoSession().clear();
            List<Network> networks = app.getDaoSession().getNetworkDao().queryBuilder()
                    .where(NetworkDao.Properties.LastActivated.eq(true))
                    .list();
            if (networks == null || networks.isEmpty()) {
                return null;
            }
            return networks.get(0).getNetworkId();
        } catch (Throwable e) {
            Log.e(TAG, "Read last activated network failed", e);
            return null;
        } finally {
            DatabaseUtils.readLock.unlock();
        }
    }
}
