/*
 * Copyright (C) 2026 The OpenFDE Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.fde.gallery3d.ui.dlna;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

/**
 * Background service that keeps the DLNA <b>Media Renderer</b> (接收端) alive:
 * it hosts the HTTP control server and the SSDP advertisement so other video
 * apps on the LAN can cast videos into FdeGallery while the app runs.
 *
 * <p>It is a plain started service (see {@link #start(Context)}) — it does not
 * need to be bound, and it restarts if the system kills it.</p>
 */
public final class DlnaRendererService extends Service {

    private static final String TAG = "DlnaRendererService";

    /** Starts the renderer service for as long as the app process is alive. */
    public static void start(Context context) {
        try {
            Intent intent = new Intent(context, DlnaRendererService.class);
            context.startService(intent);
        } catch (Exception e) {
            Log.w(TAG, "cannot start renderer service", e);
        }
    }

    /** Stops the renderer service (and its advertisement). */
    public static void stop(Context context) {
        try {
            context.stopService(new Intent(context, DlnaRendererService.class));
        } catch (Exception e) {
            Log.w(TAG, "cannot stop renderer service", e);
        }
    }

    private DlnaRendererManager manager;

    @Override
    public void onCreate() {
        super.onCreate();
        manager = DlnaRendererManager.get(this);
        manager.start();
        Log.i(TAG, "renderer started");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (manager != null && !manager.isStarted()) {
            manager.start();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (manager != null) {
            manager.stop();
            manager = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
