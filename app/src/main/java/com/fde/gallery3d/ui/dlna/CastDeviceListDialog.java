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

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import com.fde.gallery3d.R;

import java.util.ArrayList;
import java.util.List;

/**
 * Device picker dialog for DLNA casting. Shows the renderers discovered by the
 * {@link VideoCastController} (TVs / projectors / boxes), a "rescan" action and a
 * status line, then reports the chosen device through
 * {@link OnDeviceSelectedListener}.
 */
public class CastDeviceListDialog implements VideoCastController.Listener,
        DialogInterface.OnDismissListener {

    public interface OnDeviceSelectedListener {
        void onDeviceSelected(DlnaDevice device);
    }

    private final Context context;
    private final VideoCastController controller;
    private final OnDeviceSelectedListener selectionListener;

    private final AlertDialog dialog;
    private final TextView statusView;
    private final ListView listView;
    private final DeviceAdapter adapter;
    private final List<DlnaDevice> devices = new ArrayList<>();

    public CastDeviceListDialog(Context context, VideoCastController controller,
                                OnDeviceSelectedListener selectionListener) {
        this.context = context;
        this.controller = controller;
        this.selectionListener = selectionListener;

        View content = buildContentView();
        dialog = new AlertDialog.Builder(context,
                com.fde.imageeditlibrary.R.style.RoundedAlertDialog)
                .setTitle(context.getString(R.string.cast_dialog_title))
                .setView(content)
                .setCancelable(true)
                .create();
        dialog.setOnDismissListener(this);

        this.statusView = content.findViewById(R.id.tvCastStatus);
        this.listView = content.findViewById(R.id.listCastDevices);
        this.adapter = new DeviceAdapter();
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (position >= 0 && position < devices.size()) {
                onDeviceSelected(devices.get(position));
            }
        });
    }

    private View buildContentView() {
        Context c = context;
        float density = c.getResources().getDisplayMetrics().density;
        int pad = (int) (16 * density);

        LinearLayout root = new LinearLayout(c);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView status = new TextView(c);
        status.setId(R.id.tvCastStatus);
        status.setTextSize(13);
        status.setTextColor(Color.rgb(0x66, 0x66, 0x66));
        status.setPadding(0, 0, 0, (int) (6 * density));
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        root.addView(status, statusLp);

        ListView list = new ListView(c);
        list.setId(R.id.listCastDevices);
        list.setDividerHeight(0);
        list.setChoiceMode(AbsListView.CHOICE_MODE_NONE);
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (260 * density));
        root.addView(list, listLp);

        LinearLayout buttons = new LinearLayout(c);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.RIGHT);
        buttons.setPadding(0, (int) (10 * density), 0, 0);

        buttons.addView(makeButton(c, context.getString(R.string.cast_rescan),
                v -> {
                    status.setVisibility(View.VISIBLE);
                    status.setText(context.getString(R.string.cast_searching));
                    controller.startDeviceScan();
                }));
        buttons.addView(makeButton(c, context.getString(R.string.cast_cancel),
                v -> dialog.dismiss()));
        LinearLayout.LayoutParams buttonsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        root.addView(buttons, buttonsLp);
        return root;
    }

    private TextView makeButton(Context c, String text, View.OnClickListener l) {
        TextView button = new TextView(c);
        button.setText(text);
        button.setTextSize(15);
        button.setTextColor(Color.rgb(0x00, 0x8E, 0xD2));
        button.setGravity(Gravity.CENTER);
        int pad = (int) (c.getResources().getDisplayMetrics().density * 14);
        button.setPadding(pad, (int) (c.getResources().getDisplayMetrics().density * 4),
                pad, (int) (c.getResources().getDisplayMetrics().density * 4));
        button.setOnClickListener(l);
        return button;
    }

    public void show() {
        controller.addListener(this);
        dialog.show();
        statusView.setVisibility(View.VISIBLE);
        statusView.setText(context.getString(R.string.cast_searching));
        devices.clear();
        adapter.notifyDataSetChanged();
        controller.startDeviceScan();
    }

    private void onDeviceSelected(DlnaDevice device) {
        dialog.dismiss();
        if (selectionListener != null) {
            selectionListener.onDeviceSelected(device);
        }
    }

    @Override
    public void onDismiss(DialogInterface dialogInterface) {
        controller.removeListener(this);
        controller.stopDeviceScan();
    }

    @Override
    public void onDevicesChanged(List<DlnaDevice> newDevices) {
        devices.clear();
        devices.addAll(newDevices);
        adapter.notifyDataSetChanged();
        updateStatus();
    }

    @Override
    public void onScanFinished() {
        updateStatus();
    }

    @Override
    public void onStateChanged(VideoCastController.State state, DlnaDevice device, String message) {
        // not used here
    }

    private void updateStatus() {
        if (devices.isEmpty()) {
            statusView.setVisibility(View.VISIBLE);
            statusView.setText(controller.isScanning()
                    ? context.getString(R.string.cast_searching)
                    : context.getString(R.string.cast_no_device));
        } else {
            statusView.setVisibility(View.GONE);
        }
    }

    private final class DeviceAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return devices.size();
        }

        @Override
        public DlnaDevice getItem(int position) {
            return devices.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            if (convertView == null) {
                convertView = View.inflate(context, R.layout.item_cast_device, null);
            }
            DlnaDevice device = getItem(position);
            TextView name = convertView.findViewById(R.id.tvDeviceName);
            TextView info = convertView.findViewById(R.id.tvDeviceInfo);
            ImageView icon = convertView.findViewById(R.id.imgDeviceIcon);
            name.setText(device.getFriendlyName());
            String ip = "";
            String location = device.getLocation();
            if (location.startsWith("http")) {
                int slash = location.indexOf('/', location.indexOf("://") + 3);
                ip = slash > 0 ? location.substring(0, slash) : location;
            }
            String model = device.getModelName();
            StringBuilder sub = new StringBuilder();
            if (model != null && !model.isEmpty()) {
                sub.append(model);
            }
            if (ip != null && !ip.isEmpty()) {
                if (sub.length() > 0) {
                    sub.append("  ·  ");
                }
                sub.append(ip);
            }
            info.setText(sub.toString());
            icon.setImageResource(R.drawable.ic_cast_tv);
            return convertView;
        }
    }
}
