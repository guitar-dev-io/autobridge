package dev.autobridge.vrsample;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Process;
import android.widget.TextView;

/** Counts taps in its own preferences, so two instances with one count would show shared data. */
public class SampleActivity extends Activity {
    private TextView info;
    private SharedPreferences prefs;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.sample);
        info = findViewById(R.id.info);
        prefs = getSharedPreferences("sample", MODE_PRIVATE);
        findViewById(R.id.tap).setOnClickListener(v -> {
            prefs.edit().putInt("taps", prefs.getInt("taps", 0) + 1).apply();
            show();
        });
        findViewById(R.id.dialog).setOnClickListener(v -> {
            try {
                new AlertDialog.Builder(this).setMessage("Dialog").setPositiveButton("OK", null).show();
            } catch (RuntimeException e) {
                info.setText("dialog: " + e);
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        show();
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        show();
    }

    private void show() {
        Configuration c = getResources().getConfiguration();
        info.setText(getString(R.string.guest_name) + "\ntaps " + prefs.getInt("taps", 0)
                + "\npid " + Process.myPid() + " uid " + Process.myUid()
                + "\ndisplay " + getDisplay().getDisplayId()
                + "\n" + c.screenWidthDp + "x" + c.screenHeightDp + "dp"
                + "\n" + getFilesDir());
    }
}
