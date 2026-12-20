package com.local.mirror;

import android.app.Activity;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Bundle;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.DataInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.Random;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

public class ReceiverActivity extends Activity {

    private static final int UDP_PORT = 47800;
    public static final int TCP_PORT = 8899;

    private volatile boolean running = true;
    private String pin;
    private String localIp;
    private FrameLayout root;
    private SurfaceView surfaceView;
    private TextView statusTv;
    private volatile boolean surfaceReady = false;

    // 并发连接限制：最多 4 个
    private final Semaphore clientLimit = new Semaphore(4);

    // 保存监听 socket 的引用，退出页面时好关掉（这就是“第一次配对码必错”的根源）
    private ServerSocket serverSocket = null;
    private DatagramSocket udpSocket = null;

    // 当前视频尺寸 + 画面模式（点投影仪画面切换）
    private int videoW = 0, videoH = 0;
    private boolean fillMode = false; // false=适应屏幕（完整显示），true=铺满（会裁边）

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);

        // 每次进入接收端页面都重新生成（和以前一样），100000~999999 无前导 0
        pin = String.valueOf(100000 + new Random().nextInt(900000));

        localIp = getLocalIp();

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        surfaceView = new SurfaceView(this);
        FrameLayout.LayoutParams svLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER);
        root.addView(surfaceView, svLp);

        statusTv = new TextView(this);
        statusTv.setTextColor(Color.WHITE);
        statusTv.setTextSize(22);
        statusTv.setBackgroundColor(0xAA000000);
        statusTv.setPadding(24, 16, 24, 16);
        statusTv.setText("接收端已启动\n本机IP: " + localIp + "\n配对码: " + pin + "\n等待手机连接...");
        FrameLayout.LayoutParams tvLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        root.addView(statusTv, tvLp);

        setContentView(root);

        // 投屏时点一下画面：在「适应屏幕」和「铺满屏幕」之间切换
        root.setOnClickListener(v -> {
            if (videoW > 0 && videoH > 0) {
                fillMode = !fillMode;
                adjustSurface(videoW, videoH);
                Toast.makeText(this,
                        fillMode ? "画面：铺满屏幕（可能裁边）" : "画面：适应屏幕（完整显示）",
                        Toast.LENGTH_SHORT).show();
            }
        });

        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                surfaceReady = true;
                startUdpResponder();
                startTcpServer();
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                surfaceReady = false;
            }
        });
    }

    private void startUdpResponder() {
        new Thread(() -> {
            try {
                udpSocket = new DatagramSocket(UDP_PORT);
                byte[] buf = new byte[256];
                while (running) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    udpSocket.receive(p);
                    String msg = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                    if ("LMC_DISCOVER".equals(msg)) {
                        byte[] out = ("LMC_OFFER|" + TCP_PORT).getBytes(StandardCharsets.UTF_8);
                        DatagramPacket rp = new DatagramPacket(out, out.length, p.getAddress(), p.getPort());
                        udpSocket.send(rp);
                    }
                }
            } catch (Exception ignored) {
            } finally {
                try { if (udpSocket != null) udpSocket.close(); } catch (Exception ignored) {}
                udpSocket = null;
            }
        }).start();
    }

    // 每个连接独立线程，受 Semaphore 限制
    private void startTcpServer() {
        new Thread(() -> {
            try {
                serverSocket = new ServerSocket(TCP_PORT);
                while (running) {
                    Socket client = serverSocket.accept();
                    if (!clientLimit.tryAcquire()) {
                        try { client.close(); } catch (Exception ignored) {}
                        continue;
                    }
                    new Thread(() -> {
                        try {
                            handleClient(client);
                        } finally {
                            clientLimit.release();
                        }
                    }).start();
                }
            } catch (Exception ignored) {
            } finally {
                try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
                serverSocket = null;
            }
        }).start();
    }

    private void handleClient(Socket client) {
        MediaCodec decoder = null;
        Thread pump = null;
        LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>(24);
        try {
            client.setTcpNoDelay(true);
            InputStream is = client.getInputStream();
            OutputStream os = client.getOutputStream();

            // ===== 挑战-应答认证 =====
            SecureRandom sr = new SecureRandom();
            byte[] nonce = new byte[16];
            sr.nextBytes(nonce);
            os.write(("LMC_CHALLENGE|" + H264Util.toHex(nonce) + "\n").getBytes(StandardCharsets.UTF_8));
            os.flush();

            String line = H264Util.readLineRaw(is);
            if (!line.startsWith("LMC_AUTH|")) {
                os.write("ERR\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
                return;
            }
            byte[] clientHmac = H264Util.fromHex(line.substring("LMC_AUTH|".length()));
            byte[] expected = H264Util.hmacSha256(pin.getBytes(StandardCharsets.UTF_8), nonce);
            if (!Arrays.equals(clientHmac, expected)) {
                os.write("ERR\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
                return;
            }
            os.write("OK\n".getBytes(StandardCharsets.UTF_8));
            os.flush();
            // ===== 认证结束 =====

            // 认证通过后把顶部提示文字藏起来，不再遮住画面
            runOnUiThread(() -> statusTv.setVisibility(View.GONE));

            DataInputStream dis = new DataInputStream(is);

            while (running && surfaceReady) {
                int type = dis.readInt();
                if (type == 1) {
                    int w = dis.readInt();
                    int h = dis.readInt();
                    int spsLen = dis.readInt();
                    if (spsLen <= 0 || spsLen > 1024 * 1024) return;
                    byte[] sps = new byte[spsLen];
                    dis.readFully(sps);
                    int ppsLen = dis.readInt();
                    if (ppsLen <= 0 || ppsLen > 1024 * 1024) return;
                    byte[] pps = new byte[ppsLen];
                    dis.readFully(pps);
                    if (w <= 0 || h <= 0) return;

                    if (pump != null) pump.interrupt();
                    if (decoder != null) {
                        try { decoder.stop(); } catch (Exception ignored) {}
                        decoder.release();
                        decoder = null;
                    }
                    queue.clear();
                    final int fw = w, fh = h;
                    runOnUiThread(() -> adjustSurface(fw, fh));
                    try { Thread.sleep(150); } catch (InterruptedException ignored) {}
                    if (!surfaceReady) return;

                    MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", w, h);
                    fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024);
                    fmt.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
                    fmt.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
                    decoder = MediaCodec.createDecoderByType("video/avc");
                    decoder.configure(fmt, surfaceView.getHolder().getSurface(), null, 0);
                    decoder.start();

                    final MediaCodec dec = decoder;
                    pump = new Thread(() -> {
                        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                        while (running && !Thread.currentThread().isInterrupted()) {
                            try {
                                byte[] frame = queue.poll(50, TimeUnit.MILLISECONDS);
                                if (frame != null) {
                                    int inIdx = dec.dequeueInputBuffer(10000);
                                    if (inIdx >= 0) {
                                        ByteBuffer ib = dec.getInputBuffer(inIdx);
                                        if (ib != null && ib.capacity() >= frame.length) {
                                            ib.clear();
                                            ib.put(frame);
                                            dec.queueInputBuffer(inIdx, 0, frame.length, System.nanoTime() / 1000, 0);
                                        } else {
                                            dec.queueInputBuffer(inIdx, 0, 0, 0, 0);
                                        }
                                    }
                                }
                                while (true) {
                                    int outIdx = dec.dequeueOutputBuffer(bi, 0);
                                    if (outIdx >= 0) {
                                        dec.releaseOutputBuffer(outIdx, true);
                                    } else {
                                        break;
                                    }
                                }
                            } catch (Exception e) {
                                break;
                            }
                        }
                    });
                    pump.start();
                } else if (type == 2) {
                    int len = dis.readInt();
                    if (len <= 0 || len > 4 * 1024 * 1024) return;
                    byte[] frame = new byte[len];
                    dis.readFully(frame);
                    if (decoder != null) {
                        while (queue.size() > 3) queue.poll();
                        queue.offer(frame);
                    }
                } else {
                    return;
                }
            }
        } catch (Exception e) {
            runOnUiThread(() -> statusTv.setVisibility(View.VISIBLE));
            updateStatus("连接断开，等待重新连接...\n配对码: " + pin);
        } finally {
            if (pump != null) pump.interrupt();
            if (decoder != null) {
                try { decoder.stop(); } catch (Exception ignored) {}
                try { decoder.release(); } catch (Exception ignored) {}
            }
            try { client.close(); } catch (Exception ignored) {}
            runOnUiThread(() -> statusTv.setVisibility(View.VISIBLE));
        }
    }

    private void adjustSurface(int w, int h) {
        videoW = w;
        videoH = h;
        int pw = root.getWidth();
        int ph = root.getHeight();
        if (pw <= 0 || ph <= 0 || w <= 0 || h <= 0) return;

        float scale = fillMode
                ? Math.max((float) pw / w, (float) ph / h)   // 铺满：可能裁边
                : Math.min((float) pw / w, (float) ph / h);  // 适应：完整显示
        int nw = Math.max(1, (int) (w * scale));
        int nh = Math.max(1, (int) (h * scale));

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(nw, nh);
        lp.gravity = Gravity.CENTER;
        surfaceView.setLayoutParams(lp);
    }

    private void updateStatus(String text) {
        runOnUiThread(() -> statusTv.setText(text));
    }

    private String getLocalIp() {
        try {
            for (Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces(); en.hasMoreElements(); ) {
                NetworkInterface nif = en.nextElement();
                for (Enumeration<InetAddress> e2 = nif.getInetAddresses(); e2.hasMoreElements(); ) {
                    InetAddress a = e2.nextElement();
                    if (!a.isLoopbackAddress() && a instanceof Inet4Address) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return "未知";
    }

    @Override
    protected void onDestroy() {
        running = false;
        // 关键：退出页面时把监听的端口关掉，否则下次进来端口还被旧页面占着
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        try { if (udpSocket != null) udpSocket.close(); } catch (Exception ignored) {}
        super.onDestroy();
    }
}
