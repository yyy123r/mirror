package com.local.mirror;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;

public class SenderActivity extends Activity {

    private static final int REQ_CAPTURE = 1001;
    private static final int UDP_PORT = 47800;

    // ===== 清晰度：长边像素，0 = 原机分辨率不缩放 =====
    private static final String[] RES_LABEL = {
            "360p（长边 640）",
            "480p（长边 854）",
            "540p（长边 960）",
            "720p（长边 1280）",
            "900p（长边 1600）",
            "1080p（长边 1920）",
            "1440p（长边 2560）",
            "原机分辨率（不缩放）"
    };
    private static final int[] RES_EDGE = {640, 854, 960, 1280, 1600, 1920, 2560, 0};

    // ===== 帧率 =====
    private static final String[] FPS_LABEL = {
            "10 帧/秒（最省带宽）",
            "15 帧/秒",
            "20 帧/秒",
            "24 帧/秒",
            "30 帧/秒（推荐）",
            "45 帧/秒",
            "60 帧/秒（最流畅）"
    };
    private static final int[] FPS_VALUE = {10, 15, 20, 24, 30, 45, 60};

    private MediaProjectionManager mpm;
    private EditText ipEt;
    private EditText pinEt;
    private TextView statusTv;
    private Spinner resSpinner;
    private Spinner fpsSpinner;
    private int resIndex = 5;   // 默认 1080p
    private int fpsIndex = 4;   // 默认 30 帧
    private String targetIp;
    private String targetPin;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);

        LinearLayout ll = new LinearLayout(this);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setPadding(40, 40, 40, 40);
        ll.setBackgroundColor(Color.rgb(18, 18, 22));

        statusTv = new TextView(this);
        statusTv.setTextColor(Color.WHITE);
        statusTv.setTextSize(18);
        statusTv.setText("手机发送端\n1. 点搜索自动发现投影仪\n2. 输入投影仪屏幕上的6位配对码\n3. 开始整屏投屏");
        ll.addView(statusTv);

        Button searchBtn = new Button(this);
        searchBtn.setText("搜索投影仪");
        searchBtn.setOnClickListener(v -> discover());
        ll.addView(searchBtn);

        ll.addView(makeLabel("清晰度（数字越大越清楚，也越吃网）"));
        resSpinner = makeSpinner(RES_LABEL, resIndex);
        resSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) { resIndex = pos; }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        ll.addView(resSpinner);

        ll.addView(makeLabel("帧率（网差就选小一点）"));
        fpsSpinner = makeSpinner(FPS_LABEL, fpsIndex);
        fpsSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) { fpsIndex = pos; }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        ll.addView(fpsSpinner);

        ipEt = new EditText(this);
        ipEt.setHint("投影仪IP（自动发现或手动填）");
        ipEt.setTextColor(Color.WHITE);
        ipEt.setHintTextColor(Color.GRAY);
        ll.addView(ipEt);

        pinEt = new EditText(this);
        pinEt.setHint("投影仪屏幕上的6位配对码");
        pinEt.setTextColor(Color.WHITE);
        pinEt.setHintTextColor(Color.GRAY);
        pinEt.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        ll.addView(pinEt);

        Button startBtn = new Button(this);
        startBtn.setText("开始整屏投屏");
        startBtn.setOnClickListener(v -> startCapture());
        ll.addView(startBtn);

        Button stopBtn = new Button(this);
        stopBtn.setText("停止投屏");
        stopBtn.setOnClickListener(v -> {
            stopService(new Intent(this, MirrorService.class));
            updateStatus("已停止");
        });
        ll.addView(stopBtn);

        setContentView(ll);
    }

    private TextView makeLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.LTGRAY);
        tv.setTextSize(14);
        tv.setPadding(0, 20, 0, 4);
        return tv;
    }

    private Spinner makeSpinner(String[] items, int selected) {
        Spinner sp = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items);
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(ad);
        sp.setSelection(selected);
        return sp;
    }

    private void discover() {
        updateStatus("正在局域网搜索投影仪...");
        new Thread(() -> {
            try (DatagramSocket ds = new DatagramSocket()) {
                ds.setBroadcast(true);
                ds.setSoTimeout(1200);
                byte[] req = "LMC_DISCOVER".getBytes(StandardCharsets.UTF_8);
                InetAddress bcast = InetAddress.getByName("255.255.255.255");
                for (int i = 0; i < 3; i++) {
                    ds.send(new DatagramPacket(req, req.length, bcast, UDP_PORT));
                    Thread.sleep(200);
                }
                byte[] buf = new byte[256];
                DatagramPacket rp = new DatagramPacket(buf, buf.length);
                ds.receive(rp);
                String msg = new String(rp.getData(), 0, rp.getLength(), StandardCharsets.UTF_8);
                if (msg.startsWith("LMC_OFFER|")) {
                    String ip = rp.getAddress().getHostAddress();
                    runOnUiThread(() -> {
                        ipEt.setText(ip);
                        updateStatus("已发现投影仪: " + ip + "\n请输入投影仪显示的6位配对码");
                    });
                }
            } catch (Exception e) {
                updateStatus("未自动发现。请确认同一WiFi，或手动输入投影仪IP");
            }
        }).start();
    }

    private void startCapture() {
        if (MirrorService.isRunning) {
            Toast.makeText(this, "请先停止当前投屏", Toast.LENGTH_SHORT).show();
            return;
        }
        targetIp = ipEt.getText().toString().trim();
        targetPin = pinEt.getText().toString().trim();
        if (targetIp.isEmpty()) {
            Toast.makeText(this, "请先搜索或填投影仪IP", Toast.LENGTH_SHORT).show();
            return;
        }
        if (targetPin.length() != 6) {
            Toast.makeText(this, "请输入6位配对码", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent intent = mpm.createScreenCaptureIntent();
        startActivityForResult(intent, REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            Intent svc = new Intent(this, MirrorService.class);
            svc.putExtra("resultCode", resultCode);
            svc.putExtra("data", data);
            svc.putExtra("ip", targetIp);
            svc.putExtra("pin", targetPin);
            svc.putExtra("maxSize", RES_EDGE[resIndex]);
            svc.putExtra("fps", FPS_VALUE[fpsIndex]);
            // 码率不传：MirrorService 会按 分辨率×帧率 自动算
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
            updateStatus("已启动投屏服务...");
        }
    }

    private void updateStatus(String text) {
        runOnUiThread(() -> statusTv.setText(text));
    }
}
