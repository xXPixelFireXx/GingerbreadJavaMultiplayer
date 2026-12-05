package com.gingerbread.framework;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.TextView;

public final class FrameworkActivity extends Activity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView status = new TextView(this);
        status.setText("JPE 1.8.8 framework service\n"
                + "Loopback endpoint: ws://127.0.0.1:8765/wisp\n"
                + "Offline-mode Java servers only");
        status.setGravity(Gravity.CENTER);
        setContentView(status);
        startService(new Intent(this, FrameworkService.class));
    }
}
