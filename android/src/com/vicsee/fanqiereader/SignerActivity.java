package com.vicsee.fanqiereader;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 签名页：本机签名状态、设备注册、签名自检。 */
public class SignerActivity extends Activity {

    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private TextView localStatus;
    private TextView deviceText;
    private TextView resultText;
    private Button testBtn;
    private Button registerBtn;

    @Override
    protected void attachBaseContext(Context newBase) {
        boolean dark = newBase.getSharedPreferences("reader", MODE_PRIVATE)
                .getBoolean("dark_mode", false);
        Configuration cfg = new Configuration(newBase.getResources().getConfiguration());
        cfg.uiMode = (cfg.uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
                | (dark ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
        super.attachBaseContext(newBase.createConfigurationContext(cfg));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTheme(R.style.AppTheme);
        setContentView(R.layout.activity_signer);
        MobileApi.init(this);

        localStatus = findViewById(R.id.tv_local_status);
        deviceText = findViewById(R.id.tv_device);
        resultText = findViewById(R.id.tv_result);
        testBtn = findViewById(R.id.btn_test);
        registerBtn = findViewById(R.id.btn_register);

        refreshLocal();

        testBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!MobileApi.isReady()) {
                    resultText.setText("本机签名不可用：需要 arm64 手机。"
                            + "当前设备无法加载签名库，可导入全本阅读。");
                    return;
                }
                testBtn.setEnabled(false);
                resultText.setText("正在生成签名…");
                pool.execute(new Runnable() {
                    @Override public void run() {
                        String msg;
                        try {
                            msg = MobileApi.testSignature();
                        } catch (Throwable t) {
                            msg = "失败：" + t.getMessage();
                        }
                        final String text = msg;
                        ui.post(new Runnable() {
                            @Override public void run() {
                                resultText.setText(text);
                                testBtn.setEnabled(true);
                            }
                        });
                    }
                });
            }
        });

        registerBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                registerBtn.setEnabled(false);
                resultText.setText("正在注册设备…");
                pool.execute(new Runnable() {
                    @Override public void run() {
                        String msg;
                        try {
                            msg = "设备已就绪：\n" + MobileApi.registerDevice();
                        } catch (Throwable t) {
                            msg = "注册失败：" + t.getMessage();
                        }
                        final String text = msg;
                        ui.post(new Runnable() {
                            @Override public void run() {
                                resultText.setText(text);
                                registerBtn.setEnabled(true);
                                refreshLocal();
                            }
                        });
                    }
                });
            }
        });

        findViewById(R.id.btn_back).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
    }

    private void refreshLocal() {
        if (MobileApi.isReady()) {
            localStatus.setText("本机签名：已启用");
            localStatus.setTextColor(getResources().getColor(R.color.ok));
        } else {
            localStatus.setText("本机签名：不可用（需要 arm64 手机）");
            localStatus.setTextColor(getResources().getColor(R.color.error));
        }
        deviceText.setText("设备状态：" + MobileApi.deviceSummary()
                + "\n首次取锁定章时会自动注册设备。");
    }
}
