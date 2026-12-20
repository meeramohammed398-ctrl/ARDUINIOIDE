package com.roverarm.controller;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private static final long DRIVE_REPEAT_MS = 200;
    private static final long SLIDER_THROTTLE_MS = 50;
    private static final int HOME_ANGLE = 90;

    private enum ConnState { DISCONNECTED, CONNECTING, CONNECTED }

    // Bluetooth
    private BluetoothAdapter adapter;
    private volatile BluetoothSocket socket;
    private volatile OutputStream out;
    private volatile int connGeneration = 0;
    private ConnState state = ConnState.DISCONNECTED;
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();

    // UI
    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView statusBadge;
    private Button btnConnect;
    private final SeekBar[] seeks = new SeekBar[4];
    private final TextView[] values = new TextView[4];

    // Drive repeat
    private Runnable driveRepeat;

    // Slider throttle
    private final long[] lastSliderSend = new long[4];
    private final Runnable[] pendingSlider = new Runnable[4];

    private ActivityResultLauncher<String[]> permLauncher;
    private ActivityResultLauncher<Intent> enableBtLauncher;

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        adapter = bm != null ? bm.getAdapter() : null;

        permLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestMultiplePermissions(), this::onPermissionResult);
        enableBtLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(), r -> {
                    if (adapter != null && adapter.isEnabled()) showDevicePicker();
                    else toast("Bluetooth is off");
                });

        statusBadge = findViewById(R.id.statusBadge);
        btnConnect = findViewById(R.id.btnConnect);
        btnConnect.setOnClickListener(v -> {
            if (state == ConnState.DISCONNECTED) startConnectFlow();
            else disconnect("Disconnected");
        });

        setupDpad();
        setupArm();
        setState(ConnState.DISCONNECTED, "Disconnected");
    }

    @Override
    protected void onPause() {
        super.onPause();
        // Safety: never leave the rover driving when the app goes to background
        cancelDriveRepeat();
        send("S");
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        cancelDriveRepeat();
        for (int i = 0; i < 4; i++) {
            if (pendingSlider[i] != null) ui.removeCallbacks(pendingSlider[i]);
        }
        closeSocket();
        ioExecutor.shutdownNow();
    }

    // ------------------------------------------------------------------ D-pad

    @SuppressLint("ClickableViewAccessibility")
    private void setupDpad() {
        bindDrive(R.id.btnF, "F");
        bindDrive(R.id.btnB, "B");
        bindDrive(R.id.btnL, "L");
        bindDrive(R.id.btnR, "R");

        findViewById(R.id.btnStop).setOnClickListener(v -> {
            cancelDriveRepeat();
            send("S");
        });
    }

    @SuppressLint("ClickableViewAccessibility")
    private void bindDrive(int id, String cmd) {
        View b = findViewById(id);
        b.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    v.setPressed(true);
                    startDriveRepeat(cmd);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.setPressed(false);
                    cancelDriveRepeat();
                    send("S");
                    if (ev.getActionMasked() == MotionEvent.ACTION_UP) v.performClick();
                    return true;
                default:
                    return true;
            }
        });
    }

    private void startDriveRepeat(String cmd) {
        cancelDriveRepeat();
        send(cmd); // immediately
        driveRepeat = new Runnable() {
            @Override
            public void run() {
                send(cmd);
                ui.postDelayed(this, DRIVE_REPEAT_MS);
            }
        };
        ui.postDelayed(driveRepeat, DRIVE_REPEAT_MS);
    }

    private void cancelDriveRepeat() {
        if (driveRepeat != null) {
            ui.removeCallbacks(driveRepeat);
            driveRepeat = null;
        }
    }

    // ------------------------------------------------------------------ Arm

    private void setupArm() {
        int[] seekIds = {R.id.seek1, R.id.seek2, R.id.seek3, R.id.seek4};
        int[] valIds = {R.id.val1, R.id.val2, R.id.val3, R.id.val4};

        for (int i = 0; i < 4; i++) {
            final int idx = i;
            seeks[i] = findViewById(seekIds[i]);
            values[i] = findViewById(valIds[i]);
            seeks[i].setMax(180);
            seeks[i].setProgress(HOME_ANGLE);
            values[i].setText(HOME_ANGLE + "°");

            seeks[i].setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                    values[idx].setText(progress + "°");
                    if (fromUser) throttledServoSend(idx, progress);
                }

                @Override
                public void onStartTrackingTouch(SeekBar sb) { }

                @Override
                public void onStopTrackingTouch(SeekBar sb) {
                    // Always send the final value
                    if (pendingSlider[idx] != null) {
                        ui.removeCallbacks(pendingSlider[idx]);
                        pendingSlider[idx] = null;
                    }
                    sendServo(idx, sb.getProgress());
                }
            });
        }

        findViewById(R.id.btnHome).setOnClickListener(v -> {
            for (int i = 0; i < 4; i++) {
                if (pendingSlider[i] != null) {
                    ui.removeCallbacks(pendingSlider[i]);
                    pendingSlider[i] = null;
                }
                seeks[i].setProgress(HOME_ANGLE); // fromUser=false -> no S<n> send
                values[i].setText(HOME_ANGLE + "°");
            }
            send("H\n");
        });
    }

    /** Sends at most once every 50 ms per slider; the latest value is flushed at the end of the window. */
    private void throttledServoSend(int idx, int angle) {
        long now = SystemClock.uptimeMillis();
        long elapsed = now - lastSliderSend[idx];

        if (pendingSlider[idx] != null) {
            ui.removeCallbacks(pendingSlider[idx]);
            pendingSlider[idx] = null;
        }

        if (elapsed >= SLIDER_THROTTLE_MS) {
            sendServo(idx, angle);
        } else {
            pendingSlider[idx] = () -> {
                pendingSlider[idx] = null;
                sendServo(idx, seeks[idx].getProgress());
            };
            ui.postDelayed(pendingSlider[idx], SLIDER_THROTTLE_MS - elapsed);
        }
    }

    private void sendServo(int idx, int angle) {
        lastSliderSend[idx] = SystemClock.uptimeMillis();
        int a = Math.max(0, Math.min(180, angle));
        send("S" + (idx + 1) + ":" + a + "\n");
    }

    // ------------------------------------------------------------------ Permissions

    private String[] requiredPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN};
        }
        return new String[]{Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_ADMIN};
    }

    private boolean hasPermissions() {
        for (String p : requiredPermissions()) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    private void onPermissionResult(Map<String, Boolean> result) {
        if (hasPermissions()) {
            startConnectFlow();
        } else {
            toast("Bluetooth permission is required to connect");
        }
    }

    private void startConnectFlow() {
        if (adapter == null) {
            toast("This device has no Bluetooth");
            return;
        }
        if (!hasPermissions()) {
            permLauncher.launch(requiredPermissions());
            return;
        }
        if (!adapter.isEnabled()) {
            try {
                enableBtLauncher.launch(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
            } catch (SecurityException e) {
                toast("Please turn on Bluetooth");
            }
            return;
        }
        showDevicePicker();
    }

    // ------------------------------------------------------------------ Device picker

    @SuppressLint("MissingPermission")
    private void showDevicePicker() {
        Set<BluetoothDevice> bonded;
        try {
            bonded = adapter.getBondedDevices();
        } catch (SecurityException e) {
            toast("Missing Bluetooth permission");
            return;
        }
        if (bonded == null || bonded.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("No paired devices")
                    .setMessage("Pair your HC-05 first in Android Bluetooth settings (default PIN 1234 or 0000).")
                    .setPositiveButton("Open settings", (d, w) ->
                            startActivity(new Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)))
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }

        // HC-05 / HC-06 first
        List<BluetoothDevice> devices = new ArrayList<>();
        for (BluetoothDevice d : bonded) {
            if (isHc(d)) devices.add(d);
        }
        for (BluetoothDevice d : bonded) {
            if (!isHc(d)) devices.add(d);
        }

        String[] labels = new String[devices.size()];
        for (int i = 0; i < devices.size(); i++) {
            BluetoothDevice d = devices.get(i);
            String name = d.getName() != null ? d.getName() : "Unknown";
            labels[i] = name + "\n" + d.getAddress();
        }

        new AlertDialog.Builder(this)
                .setTitle("Select paired device")
                .setItems(labels, (dlg, which) -> connect(devices.get(which)))
                .setNegativeButton("Cancel", null)
                .show();
    }

    @SuppressLint("MissingPermission")
    private boolean isHc(BluetoothDevice d) {
        try {
            String n = d.getName();
            return n != null && n.toUpperCase().startsWith("HC-0");
        } catch (SecurityException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ Connection (background)

    @SuppressLint("MissingPermission")
    private void connect(BluetoothDevice device) {
        closeSocket();
        final int gen = ++connGeneration;
        String name;
        try {
            name = device.getName() != null ? device.getName() : device.getAddress();
        } catch (SecurityException e) {
            name = device.getAddress();
        }
        final String devName = name;
        setState(ConnState.CONNECTING, "Connecting…");

        new Thread(() -> {
            try {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                        || ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN)
                        == PackageManager.PERMISSION_GRANTED) {
                    adapter.cancelDiscovery();
                }
            } catch (SecurityException ignored) { }

            BluetoothSocket s = openSocket(device);
            if (gen != connGeneration) { // user cancelled meanwhile
                closeQuietly(s);
                return;
            }
            if (s == null) {
                ui.post(() -> {
                    setState(ConnState.DISCONNECTED, "Disconnected");
                    toast("Could not connect to " + devName);
                });
                return;
            }
            try {
                socket = s;
                out = s.getOutputStream();
                InputStream in = s.getInputStream();
                ui.post(() -> {
                    setState(ConnState.CONNECTED, "Connected: " + devName);
                    toast("Connected to " + devName);
                });
                readLoop(in, gen);
            } catch (IOException e) {
                handleConnectionLost(gen);
            }
        }, "bt-connect").start();
    }

    /** Tries secure SPP, then insecure SPP, then the RFCOMM channel 1 fallback many HC-05 boards need. */
    @SuppressLint("MissingPermission")
    private BluetoothSocket openSocket(BluetoothDevice device) {
        BluetoothSocket s = null;
        try {
            s = device.createRfcommSocketToServiceRecord(SPP_UUID);
            s.connect();
            return s;
        } catch (IOException | SecurityException e) {
            closeQuietly(s);
        }
        try {
            s = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID);
            s.connect();
            return s;
        } catch (IOException | SecurityException e) {
            closeQuietly(s);
        }
        try {
            Method m = device.getClass().getMethod("createRfcommSocket", int.class);
            s = (BluetoothSocket) m.invoke(device, 1);
            if (s != null) {
                s.connect();
                return s;
            }
        } catch (Exception e) {
            closeQuietly(s);
        }
        return null;
    }

    /** Reads (and discards) incoming bytes; its main job is to detect a dropped link. */
    private void readLoop(InputStream in, int gen) {
        byte[] buf = new byte[64];
        try {
            while (gen == connGeneration) {
                int n = in.read(buf);
                if (n < 0) break;
            }
        } catch (IOException ignored) { }
        handleConnectionLost(gen);
    }

    private void handleConnectionLost(int gen) {
        if (gen != connGeneration) return;
        ui.post(() -> {
            if (gen != connGeneration) return;
            cancelDriveRepeat();
            closeSocket();
            setState(ConnState.DISCONNECTED, "Disconnected");
            toast("Connection lost");
        });
    }

    private void disconnect(String label) {
        cancelDriveRepeat();
        if (out != null) {
            send("S"); // stop the rover before closing
        }
        connGeneration++;
        final BluetoothSocket s = socket;
        socket = null;
        // Close after the queued 'S' has been written
        ioExecutor.execute(() -> {
            out = null;
            closeQuietly(s);
        });
        setState(ConnState.DISCONNECTED, label);
    }

    private void closeSocket() {
        connGeneration++;
        BluetoothSocket s = socket;
        socket = null;
        out = null;
        closeQuietly(s);
    }

    private static void closeQuietly(BluetoothSocket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) { }
    }

    // ------------------------------------------------------------------ Sending (background)

    private void send(String msg) {
        if (out == null || ioExecutor.isShutdown()) return;
        final byte[] data = msg.getBytes(StandardCharsets.US_ASCII);
        final int gen = connGeneration;
        try {
            ioExecutor.execute(() -> {
                OutputStream o = out;
                if (o == null) return;
                try {
                    o.write(data);
                    o.flush();
                } catch (IOException e) {
                    handleConnectionLost(gen);
                }
            });
        } catch (Exception ignored) {
            // executor rejected (shutting down)
        }
    }

    // ------------------------------------------------------------------ UI helpers

    private void setState(ConnState s, String label) {
        state = s;
        statusBadge.setText(label);
        int color;
        switch (s) {
            case CONNECTED:
                color = ContextCompat.getColor(this, R.color.ok);
                btnConnect.setText("Disconnect");
                break;
            case CONNECTING:
                color = ContextCompat.getColor(this, R.color.warn);
                btnConnect.setText("Cancel");
                break;
            default:
                color = ContextCompat.getColor(this, R.color.muted);
                btnConnect.setText("Connect");
                break;
        }
        if (statusBadge.getBackground() instanceof GradientDrawable) {
            GradientDrawable bg = (GradientDrawable) statusBadge.getBackground().mutate();
            bg.setColor(color);
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
