package com.local.mirror;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Surface;
import android.view.WindowManager;
import android.widget.Toast;

import java.io.DataOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

public class MirrorService extends Service {

    private static final String CHANNEL_ID = "mirror";
    private static final int NOTIF_ID = 1;

    public static volatile boolean isRunning = false;

    private volatile boolean running = false;
    private Thread worker;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, buildNotification("正在准备投屏"),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NOTIF_ID, buildNotification("正在准备投屏"));
            }
        } catch (Exception e) {
            fail("前台服务启动失败: " + e.getMessage());
            return START_NOT_STICKY;
        }

        if (isRunning) return START_NOT_STICKY;
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        // 修复：RESULT_OK 本身就是 -1，默认值不能再用 -1，否则成功会被当成“参数缺失”
        int resultCode = intent.getIntExtra("resultCode", 0);
        Intent data = intent.getParcelableExtra("data");
        String ip = intent.getStringExtra("ip");
        String pin = intent.getStringExtra("pin");
        int maxSize = intent.getIntExtra("maxSize", 1920);

        // 注意：fps 会被下面的 Lambda 捕获，被 if 改过就不能直接捕获了，
        // 所以先用 fpsRaw 改好，再放进 final 的 fps 里。
        int fpsRaw = intent.getIntExtra("fps", 30);
        if (fpsRaw < 5) fpsRaw = 5;
        if (fpsRaw > 60) fpsRaw = 60;
        final int fps = fpsRaw;

        int bitrate = intent.getIntExtra("bitrate", 0);   // 0 = 自动

        if (resultCode != android.app.Activity.RESULT_OK || data == null || ip == null || pin == null) {
            fail("启动参数缺失");
            return START_NOT_STICKY;
        }

        isRunning = true;
        running = true;
        worker = new Thread(() -> runMirror(resultCode, data, ip, pin, maxSize, fps, bitrate));
        worker.start();

        return START_NOT_STICKY;
    }

    private void fail(String msg) {
        updateNotification(msg);
        new Handler(Looper.getMainLooper()).post(() ->
                Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_LONG).show());
        isRunning = false;
        running = false;
        stopSelf();
    }

    private Notification buildNotification(String text) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "投屏", NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(ch);
            }
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        return b.setContentTitle("本地同屏")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setOngoing(true)
                .build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(NOTIF_ID, buildNotification(text));
    }

    private void runMirror(int resultCode, Intent data, String ip, String pin,
                           int maxSize, int fps, int bitrate) {
        MediaProjection mp = null;
        VirtualDisplay vd = null;
        MediaCodec encoder = null;
        Socket socket = null;
        PowerManager.WakeLock wl = null;

        try {
            MediaProjectionManager mpm = (MediaProjectionManager)
                    getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            mp = mpm.getMediaProjection(resultCode, data);
            if (mp == null) {
                fail("获取录屏权限失败");
                return;
            }

            mp.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    running = false;
                }
            }, null);

            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LocalMirror:send");
            wl.acquire(60 * 60 * 1000L);

            updateNotification("正在连接投影仪 " + ip);
            socket = new Socket();
            socket.connect(new InetSocketAddress(ip, ReceiverActivity.TCP_PORT), 5000);
            socket.setTcpNoDelay(true);

            OutputStream os = socket.getOutputStream();
            InputStream is = socket.getInputStream();

            String challengeLine = H264Util.readLineRaw(is);
            if (!challengeLine.startsWith("LMC_CHALLENGE|")) {
                fail("协议错误");
                return;
            }
            byte[] nonce = H264Util.fromHex(
                    challengeLine.substring("LMC_CHALLENGE|".length()));
            byte[] pinBytes = pin.getBytes(StandardCharsets.UTF_8);
            byte[] hmac = H264Util.hmacSha256(pinBytes, nonce);
            os.write(("LMC_AUTH|" + H264Util.toHex(hmac) + "\n")
                    .getBytes(StandardCharsets.UTF_8));
            os.flush();

            String resp = H264Util.readLineRaw(is);
            if (!"OK".equals(resp)) {
                fail("配对码错误");
                return;
            }

            updateNotification("已连接，正在启动编码...");

            WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            DisplayMetrics dm = new DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(dm);
            int origW = dm.widthPixels;
            int origH = dm.heightPixels;
            float scale = maxSize <= 0 ? 1f : Math.min(1f, (float) maxSize / Math.max(origW, origH));
            int encW = Math.max(16, (((int) (origW * scale)) / 16) * 16);
            int encH = Math.max(16, (((int) (origH * scale)) / 16) * 16);
            int useBitrate = bitrate > 0 ? bitrate : autoBitrate(encW, encH, fps);

            MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", encW, encH);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, useBitrate);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

            encoder = MediaCodec.createEncoderByType("video/avc");
            encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);

            Surface inputSurface = encoder.createInputSurface();
            encoder.start();

            vd = mp.createVirtualDisplay("LocalMirrorVD",
                    encW, encH, dm.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    inputSurface, null, null);

            DataOutputStream dos = new DataOutputStream(os);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean configSent = false;
            int lastRotation = wm.getDefaultDisplay().getRotation();
            long lastRotCheck = 0;

            updateNotification("投屏中... 保持手机亮屏");

            while (running) {
                // 每 0.5 秒看一次手机方向；横竖屏一变就按新尺寸重建编码器
                long nowMs = SystemClock.elapsedRealtime();
                if (nowMs - lastRotCheck >= 500) {
                    lastRotCheck = nowMs;
                    int rot = wm.getDefaultDisplay().getRotation();
                    if (rot != lastRotation) {
                        lastRotation = rot;

                        DisplayMetrics nd = new DisplayMetrics();
                        wm.getDefaultDisplay().getRealMetrics(nd);
                        float ns = maxSize <= 0 ? 1f
                                : Math.min(1f, (float) maxSize / Math.max(nd.widthPixels, nd.heightPixels));
                        int neW = Math.max(16, (((int) (nd.widthPixels * ns)) / 16) * 16);
                        int neH = Math.max(16, (((int) (nd.heightPixels * ns)) / 16) * 16);

                        if (vd != null) { vd.release(); vd = null; }
                        if (encoder != null) {
                            try { encoder.stop(); } catch (Exception ignored) {}
                            try { encoder.release(); } catch (Exception ignored) {}
                            encoder = null;
                        }
                        encW = neW;
                        encH = neH;
                        int nbitrate = bitrate > 0 ? bitrate : autoBitrate(encW, encH, fps);

                        MediaFormat nfmt = MediaFormat.createVideoFormat("video/avc", encW, encH);
                        nfmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                        nfmt.setInteger(MediaFormat.KEY_BIT_RATE, nbitrate);
                        nfmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                        nfmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

                        encoder = MediaCodec.createEncoderByType("video/avc");
                        encoder.configure(nfmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                        Surface newSurface = encoder.createInputSurface();
                        encoder.start();
                        vd = mp.createVirtualDisplay("LocalMirrorVD",
                                encW, encH, nd.densityDpi,
                                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                                newSurface, null, null);
                        configSent = false;
                    }
                }

                int idx = encoder.dequeueOutputBuffer(info, 10000);

                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = encoder.getOutputFormat();
                    byte[] sps = H264Util.toBytes(outFmt.getByteBuffer("csd-0"));
                    byte[] pps = H264Util.toBytes(outFmt.getByteBuffer("csd-1"));
                    if (sps != null && pps != null) {
                        sendConfig(dos, encW, encH, sps, pps);
                        configSent = true;
                    }
                } else if (idx >= 0) {
                    ByteBuffer buf = encoder.getOutputBuffer(idx);
                    int flags = info.flags;

                    if ((flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        if (!configSent && buf != null && info.size > 0) {
                            byte[] raw = new byte[info.size];
                            buf.position(info.offset);
                            buf.get(raw);
                            List<byte[]> nals = H264Util.splitNals(raw, 0, raw.length);
                            byte[] sps = null, pps = null;
                            for (byte[] n : nals) {
                                int t = H264Util.nalType(n);
                                if (t == 7) sps = n;
                                if (t == 8) pps = n;
                            }
                            if (sps != null && pps != null) {
                                sendConfig(dos, encW, encH, sps, pps);
                                configSent = true;
                            }
                        }
                    } else if (info.size > 0 && configSent) {
                        byte[] frame = new byte[info.size];
                        buf.position(info.offset);
                        buf.get(frame);
                        dos.writeInt(2);
                        dos.writeInt(frame.length);
                        dos.write(frame);
                        dos.flush();
                    }
                    encoder.releaseOutputBuffer(idx, false);
                }
            }
        } catch (Exception e) {
            fail("异常: " + e.getClass().getSimpleName() + " " + e.getMessage());
        } finally {
            running = false;
            if (vd != null) vd.release();
            if (encoder != null) {
                try { encoder.stop(); } catch (Exception ignored) {}
                try { encoder.release(); } catch (Exception ignored) {}
            }
            if (mp != null) {
                try { mp.stop(); } catch (Exception ignored) {}
            }
            if (socket != null) {
                try { socket.close(); } catch (Exception ignored) {}
            }
            if (wl != null && wl.isHeld()) wl.release();
            isRunning = false;
            stopSelf();
        }
    }

    // 按 分辨率×帧率 估算码率：1080p30 ≈ 6 Mbps，720p30 ≈ 2.8 Mbps
    private static int autoBitrate(int w, int h, int fps) {
        long b = (long) w * h * fps / 10;
        if (b < 1_000_000) b = 1_000_000;
        if (b > 30_000_000) b = 30_000_000;
        return (int) b;
    }

    private void sendConfig(DataOutputStream dos, int w, int h,
                            byte[] sps, byte[] pps) throws Exception {
        dos.writeInt(1);
        dos.writeInt(w);
        dos.writeInt(h);
        dos.writeInt(sps.length);
        dos.write(sps);
        dos.writeInt(pps.length);
        dos.write(pps);
        dos.flush();
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        running = false;
        if (worker != null) worker.interrupt();
        super.onDestroy();
    }
}
