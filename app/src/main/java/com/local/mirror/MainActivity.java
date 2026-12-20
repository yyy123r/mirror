package com.local.mirror;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout ll = new LinearLayout(this);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setGravity(Gravity.CENTER);
        ll.setBackgroundColor(Color.rgb(18, 18, 22));
        ll.setPadding(40, 40, 40, 40);

        TextView tv = new TextView(this);
        tv.setText("纯局域网开源同屏\n无联网上传 · 无 Shizuku");
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(20);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(0, 0, 0, 40);
        ll.addView(tv);

        Button recv = new Button(this);
        recv.setText("【接收端】装在投影仪");
        recv.setTextSize(18);
        recv.setOnClickListener(v -> startActivity(new Intent(this, ReceiverActivity.class)));
        ll.addView(recv);

        Button send = new Button(this);
        send.setText("【发送端】装在手机");
        send.setTextSize(18);
        send.setOnClickListener(v -> startActivity(new Intent(this, SenderActivity.class)));
        ll.addView(send);

        setContentView(ll);
    }
}
