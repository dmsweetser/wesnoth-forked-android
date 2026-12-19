/*
	Copyright (C) 2026
	by Daniel Sweetser
	Part of the Battle for Wesnoth Project https://www.wesnoth.org/

	This program is free software; you can redistribute it and/or modify
	it under the terms of the GNU General Public License as published by
	the Free Software Foundation; either version 2 of the License, or
	(at your option) any later version.
	This program is distributed in the hope that it will be useful,
	but WITHOUT ANY WARRANTY.

	See the COPYING file for more details.
*/

package org.wesnoth.Wesnoth;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.MultiFormatWriter;
import com.google.zxing.common.BitMatrix;

/**
 * The "You're hosting" screen (Stage 3, design/WESNOTHD-DESIGN.md
 * section 5). Opening it starts WesnothServerService; the screen
 * then shows this phone's LAN address and port -- as text and as a
 * QR code -- so a second phone nearby can join with the stock
 * client's Connect to Server dialog. The host joins their own game
 * the same way, against 127.0.0.1.
 *
 * Leaving this screen does not stop the server: it keeps running in
 * the foreground service until "Stop Hosting" (here or in the
 * notification) or until it shuts itself down after everyone has
 * left.
 */
public class HostGameActivity extends Activity {
	private static final String TAG = "HostGameActivity";

	private TextView statusView;
	private TextView addressView;
	private TextView helpView;
	private ImageView qrView;

	private final Handler handler = new Handler(Looper.getMainLooper());
	private String shownQrContent = null;

	private final Runnable refresher = new Runnable() {
		@Override
		public void run() {
			refresh();
			handler.postDelayed(this, 1000);
		}
	};

	@Override
	protected void onCreate(Bundle savedState) {
		super.onCreate(savedState);
		setContentView(R.layout.activity_host);

		statusView = findViewById(R.id.host_status);
		addressView = findViewById(R.id.host_address);
		helpView = findViewById(R.id.host_help);
		qrView = findViewById(R.id.host_qr);

		Button stopButton = findViewById(R.id.host_stop);
		stopButton.setOnClickListener(e -> {
			WesnothServerService.stop(this);
			finish();
		});
		Button doneButton = findViewById(R.id.host_done);
		doneButton.setOnClickListener(e -> finish());

		// The hosting notification needs the runtime notification
		// permission on Android 13+; without it the server still
		// runs, its notification just stays out of the drawer.
		if (Build.VERSION.SDK_INT >= 33
			&& checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
			requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, 1);
		}

		WesnothServerService.start(this);
		refresh();
	}

	@Override
	protected void onResume() {
		super.onResume();
		handler.post(refresher);
	}

	@Override
	protected void onPause() {
		handler.removeCallbacks(refresher);
		super.onPause();
	}

	private void refresh() {
		WesnothServerService.State state = WesnothServerService.getState();
		String ip = findLanAddress();

		switch (state) {
			case STARTING:
				statusView.setText("Starting server...");
				break;
			case RUNNING:
				statusView.setText("You're hosting a local game");
				break;
			case FAILED:
				statusView.setText("The server could not start");
				break;
			default:
				statusView.setText("The server is not running");
				break;
		}

		if (state == WesnothServerService.State.FAILED) {
			helpView.setText(WesnothServerService.getDetail());
			addressView.setText("");
			setQr(null);
			return;
		}

		if (ip == null) {
			addressView.setText("No network address yet");
			helpView.setText("Connect this phone to the same Wi-Fi as the other phone, "
				+ "or turn on this phone's hotspot and have the other phone join it. "
				+ "This screen updates itself once an address appears.");
			setQr(null);
			return;
		}

		String address = ip + ":" + WesnothServerService.PORT;
		addressView.setText(address);
		setQr(address);
		helpView.setText("On the other phone: open Wesnoth, tap Multiplayer, type "
			+ ip + " as the address and tap Connect.\n\n"
			+ "On this phone: tap \"Back to Wesnoth\", start the game, tap Multiplayer "
			+ "and connect to 127.0.0.1 to join your own server and create the game.\n\n"
			+ "The server keeps running while you play. It shuts down on its own "
			+ "after everyone has left, or use Stop Hosting.");
	}

	private void setQr(String content) {
		if (content == null) {
			qrView.setImageBitmap(null);
			shownQrContent = null;
			return;
		}
		if (content.equals(shownQrContent)) {
			return;
		}
		Bitmap qr = makeQrBitmap(content);
		if (qr != null) {
			qrView.setImageBitmap(qr);
			shownQrContent = content;
		}
	}

	private Bitmap makeQrBitmap(String content) {
		try {
			int size = 512;
			BitMatrix matrix = new MultiFormatWriter().encode(content, BarcodeFormat.QR_CODE, size, size);
			Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565);
			for (int x = 0; x < size; x++) {
				for (int y = 0; y < size; y++) {
					bitmap.setPixel(x, y, matrix.get(x, y) ? Color.BLACK : Color.WHITE);
				}
			}
			return bitmap;
		} catch (Exception e) {
			Log.e(TAG, "Could not generate QR code", e);
			return null;
		}
	}

	/**
	 * This phone's IPv4 address on the local network, preferring a
	 * Wi-Fi or hotspot interface. Null when no suitable interface is
	 * up (no Wi-Fi, no hotspot). No permission is needed to
	 * enumerate the device's own interfaces.
	 */
	private static String findLanAddress() {
		String fallback = null;
		try {
			Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
			while (interfaces != null && interfaces.hasMoreElements()) {
				NetworkInterface iface = interfaces.nextElement();
				if (!iface.isUp() || iface.isLoopback() || iface.isVirtual()) {
					continue;
				}
				Enumeration<InetAddress> addresses = iface.getInetAddresses();
				while (addresses.hasMoreElements()) {
					InetAddress address = addresses.nextElement();
					if (address instanceof Inet4Address && address.isSiteLocalAddress()) {
						String name = iface.getName();
						if (name.startsWith("wlan") || name.startsWith("ap")) {
							return address.getHostAddress();
						}
						if (fallback == null) {
							fallback = address.getHostAddress();
						}
					}
				}
			}
		} catch (Exception e) {
			Log.e(TAG, "Could not enumerate network interfaces", e);
		}
		return fallback;
	}
}
