package org.tphdrecomp.tphd;

import android.app.Activity;
import android.app.Presentation;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;

/**
 * The GamePad picture on a second display, as on the Wii U GamePad: the AYN Thor's lower screen (or any
 * presentation display, such as a cast screen). A Presentation with a SurfaceView goes there and its
 * surface is handed to the renderer (runtime/src/gfx/vulkan/backend.cpp, "Android second display"),
 * which presents the GamePad picture to it; touches on it are the GamePad's touch screen.
 * Everything here runs on the UI thread.
 */
final class GamePadDisplay implements DisplayManager.DisplayListener {
    private static final String TAG = "tphd-display";
    private static long sequence;  // surface generations, increasing across instances

    private final Activity activity;
    private final DisplayManager manager;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Presentation presentation;
    private long generation;
    private boolean started;

    private static native void publishSurface(android.view.Surface surface, int width, int height, long generation);
    private static native boolean touch(float x, float y, boolean down, boolean dragging, long generation);

    GamePadDisplay(Activity activity) {
        this.activity = activity;
        this.manager = activity.getSystemService(DisplayManager.class);
    }

    void start() {
        if (started || manager == null) return;
        started = true;
        manager.registerDisplayListener(this, handler);
        refresh();
    }

    void stop() {
        if (!started) return;
        started = false;
        manager.unregisterDisplayListener(this);
        close();
    }

    private void close() {
        // a new generation first: dismiss() may destroy the surface right away
        generation = ++sequence;
        publish(null, 0, 0, generation);
        Presentation old = presentation;
        presentation = null;
        if (old != null) old.dismiss();
    }

    private static void publish(android.view.Surface surface, int width, int height, long generation) {
        try {
            publishSurface(surface, width, height, generation);
        } catch (UnsatisfiedLinkError e) {
            Log.w(TAG, "game library not loaded yet: " + e.getMessage());
        }
    }

    /** The second display to use: a presentation display other than the activity's own, lowest id first. */
    private Display pick() {
        Display main = activity.getDisplay();
        int mainId = main != null ? main.getDisplayId() : Display.DEFAULT_DISPLAY;
        Display pick = null;
        for (Display d : manager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)) {
            if (d.getDisplayId() == mainId || !d.isValid()) continue;
            if (pick == null || d.getDisplayId() < pick.getDisplayId()) pick = d;
        }
        return pick;
    }

    private void refresh() {
        if (!started) return;
        Display target = pick();
        if (presentation != null && target != null && presentation.getDisplay().getDisplayId() == target.getDisplayId())
            return;
        close();
        if (target == null) return;
        final long token = generation;
        Log.i(TAG, "GamePad picture on display " + target.getDisplayId() + " (" + target.getName() + ")");
        Presentation next = new Presentation(activity, target) {
            @Override
            protected void onCreate(Bundle state) {
                super.onCreate(state);
                setCancelable(false);
                // the controller's keys stay with the game's activity
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON |
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
                setContentView(surfaceView(token));
                TphdActivity.hideSystemBars(getWindow());
            }
        };
        next.setOnDismissListener(dialog -> {
            if (presentation != next) return;  // closed by us
            presentation = null;
            generation = ++sequence;
            publish(null, 0, 0, generation);
            handler.postDelayed(this::refresh, 500);  // dismissed by the system: try again
        });
        presentation = next;
        try {
            next.show();
        } catch (WindowManager.InvalidDisplayException | WindowManager.BadTokenException | SecurityException e) {
            Log.w(TAG, "second display refused: " + e);
            presentation = null;
            generation = ++sequence;
        }
    }

    private SurfaceView surfaceView(final long token) {
        SurfaceView view = new SurfaceView(activity);
        view.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) { }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                if (started && generation == token) publish(holder.getSurface(), width, height, token);
            }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                if (generation == token) publish(null, 0, 0, token);
            }
        });
        view.setOnTouchListener(new View.OnTouchListener() {
            private int pointer = -1;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (generation != token || v.getWidth() == 0 || v.getHeight() == 0) return false;
                int action = e.getActionMasked();
                try {
                    if (action == MotionEvent.ACTION_DOWN) {
                        int i = e.getActionIndex();
                        boolean on = touch(e.getX(i) / v.getWidth(), e.getY(i) / v.getHeight(), true, false, token);
                        pointer = on ? e.getPointerId(i) : -1;
                        return on;
                    }
                    if (pointer < 0) return false;
                    int i = e.findPointerIndex(pointer);
                    boolean up = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL ||
                            (action == MotionEvent.ACTION_POINTER_UP && e.getPointerId(e.getActionIndex()) == pointer);
                    if (up || i < 0) {
                        touch(0, 0, false, true, token);
                        pointer = -1;
                    } else if (action == MotionEvent.ACTION_MOVE) {
                        touch(e.getX(i) / v.getWidth(), e.getY(i) / v.getHeight(), true, true, token);
                    }
                    return true;
                } catch (UnsatisfiedLinkError ignored) {
                    return false;
                }
            }
        });
        return view;
    }

    @Override public void onDisplayAdded(int id) { refresh(); }
    @Override public void onDisplayRemoved(int id) { refresh(); }
    @Override public void onDisplayChanged(int id) { refresh(); }
}
