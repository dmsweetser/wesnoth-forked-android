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

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

/**
 * Hosts a local multiplayer game by running the bundled wesnothd
 * server binary as a separate OS process (Option A of
 * design/WESNOTHD-DESIGN.md, Stage 3).
 *
 * The server ships inside the APK as libwesnothd.so, so the package
 * manager extracts it into the app's nativeLibraryDir -- the one
 * app-owned location Android allows executing code from. The daemon
 * keeps its own main(), its own process and its own crash boundary;
 * nothing here runs unless the user explicitly chooses
 * "Host Local Game". A user who never hosts never starts this
 * service and sees no behaviour change.
 *
 * Lifecycle: start() from HostGameActivity; the service execs the
 * daemon, waits until port 15000 accepts a loopback connection, and
 * then sits in the foreground with a persistent notification. Stop
 * paths are the notification's "Stop hosting" action, the hosting
 * screen's stop button, and the daemon exiting on its own (the
 * bundled LAN config auto-shuts it down after all players leave).
 */
public class WesnothServerService extends Service {
	private static final String TAG = "WesnothServerService";

	public static final String ACTION_STOP = "org.wesnoth.Wesnoth.STOP_SERVER";

	/** wesnothd's hard-coded default port; the stock client's connect dialog defaults to it too. */
	public static final int PORT = 15000;

	/**
	 * NSD (mDNS/Bonjour) service type advertised while hosting, so
	 * another phone on the same Wi-Fi can find this server from the
	 * "Join Local Game" screen instead of typing its address (LAN
	 * auto-detect, the Stage 3 follow-up). The join screen browses
	 * for this exact type; the two must never drift apart.
	 */
	public static final String NSD_SERVICE_TYPE = "_wesnothd._tcp";

	private static final int NOTIFICATION_ID = 15000;
	private static final String CHANNEL_ID = "wesnoth_server";

	public enum State { STOPPED, STARTING, RUNNING, FAILED }

	private static volatile State state = State.STOPPED;
	private static volatile String detail = "";
	private static volatile boolean stopRequested = false;

	private Process serverProcess;
	private PowerManager.WakeLock wakeLock;

	/** NSD operations are posted to the main thread, whose looper the platform's NSD callbacks expect. */
	private final Handler mainHandler = new Handler(Looper.getMainLooper());
	/** Non-null only while an NSD advertisement is registered (or registering). */
	private volatile NsdManager.RegistrationListener registrationListener;

	public static State getState() {
		return state;
	}

	public static String getDetail() {
		return detail;
	}

	public static boolean isHosting() {
		return state == State.STARTING || state == State.RUNNING;
	}

	public static void start(Context context) {
		Intent intent = new Intent(context, WesnothServerService.class);
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
			context.startForegroundService(intent);
		} else {
			context.startService(intent);
		}
	}

	public static void stop(Context context) {
		Intent intent = new Intent(context, WesnothServerService.class);
		intent.setAction(ACTION_STOP);
		context.startService(intent);
	}

	@Override
	public int onStartCommand(Intent intent, int flags, int startId) {
		if (intent != null && ACTION_STOP.equals(intent.getAction())) {
			stopServer();
			stopSelf();
			return START_NOT_STICKY;
		}
		if (serverProcess != null && isAlive(serverProcess)) {
			// Already hosting (e.g. the hosting screen was reopened):
			// just refresh the notification and carry on.
			updateNotification();
			return START_STICKY;
		}

		stopRequested = false;
		state = State.STARTING;
		detail = "Starting server...";
		createNotificationChannel();
		startForeground(NOTIFICATION_ID, buildNotification("Starting server..."));
		acquireWakeLock();
		new Thread(this::startServer, "wesnothd-launcher").start();
		return START_STICKY;
	}

	/** Worker thread: prepare files, exec the daemon, wait for its port. */
	private void startServer() {
		try {
			File serverDir = new File(getFilesDir(), "wesnothd");
			if (!serverDir.exists() && !serverDir.mkdirs()) {
				fail("Could not create the server directory.");
				return;
			}
			File configFile = writeConfig(serverDir);

			File exe = new File(getApplicationInfo().nativeLibraryDir, "libwesnothd.so");
			if (!exe.exists()) {
				fail("The server program is missing from the app installation.");
				return;
			}

			File logFile = new File(serverDir, "wesnothd.log");
			ProcessBuilder pb = new ProcessBuilder(
				exe.getAbsolutePath(),
				"-c", configFile.getAbsolutePath(),
				"-p", String.valueOf(PORT));
			pb.directory(serverDir);
			pb.environment().put("LD_LIBRARY_PATH", getApplicationInfo().nativeLibraryDir);
			pb.redirectErrorStream(true);
			pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile));
			serverProcess = pb.start();
			Log.i(TAG, "wesnothd started, waiting for port " + PORT);

			new Thread(this::watchProcess, "wesnothd-watcher").start();

			for (int i = 0; i < 60 && !stopRequested; i++) {
				if (!isAlive(serverProcess)) {
					fail("The server exited while starting.");
					return;
				}
				if (canConnect()) {
					state = State.RUNNING;
					detail = "Hosting on port " + PORT;
					updateNotification();
					startAdvertising();
					Log.i(TAG, "wesnothd is accepting connections");
					return;
				}
				try {
					Thread.sleep(250);
				} catch (InterruptedException e) {
					return;
				}
			}
			if (!stopRequested) {
				fail("The server did not open port " + PORT + " in time.");
			}
		} catch (Exception e) {
			Log.e(TAG, "Failed to start wesnothd", e);
			fail("Failed to start the server: " + e.getMessage());
		}
	}

	/**
	 * Copies the bundled config template into the server directory,
	 * substituting the device's real filesDir for the @FILESDIR@
	 * template marker (see res/raw/wesnothd_cfg.txt). Rewritten on
	 * every start so it can never go stale.
	 */
	private File writeConfig(File serverDir) throws IOException {
		String template;
		try (InputStream in = getResources().openRawResource(R.raw.wesnothd_cfg)) {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] buffer = new byte[4096];
			int len;
			while ((len = in.read(buffer)) > 0) {
				out.write(buffer, 0, len);
			}
			template = new String(out.toByteArray(), StandardCharsets.UTF_8);
		}
		String config = template.replace("@FILESDIR@", getFilesDir().getAbsolutePath());
		File configFile = new File(serverDir, "wesnothd.cfg");
		try (FileOutputStream out = new FileOutputStream(configFile)) {
			out.write(config.getBytes(StandardCharsets.UTF_8));
		}
		return configFile;
	}

	/**
	 * Reaps the daemon. If it exits on its own -- the bundled LAN
	 * config shuts it down after all players have left -- the whole
	 * service winds down with it.
	 */
	private void watchProcess() {
		Process process = serverProcess;
		if (process == null) {
			return;
		}
		int code;
		try {
			code = process.waitFor();
		} catch (InterruptedException e) {
			return;
		}
		if (!stopRequested) {
			Log.i(TAG, "wesnothd exited on its own (code " + code + ")");
			state = State.STOPPED;
			detail = "The server shut down.";
			stopAdvertising();
			releaseWakeLock();
			stopForeground(true);
			stopSelf();
		}
	}

	private void stopServer() {
		stopRequested = true;
		Process process = serverProcess;
		serverProcess = null;
		if (process != null) {
			// SIGTERM; wesnothd shuts down cleanly on it.
			process.destroy();
		}
		state = State.STOPPED;
		detail = "";
		stopAdvertising();
		releaseWakeLock();
	}

	private void fail(String message) {
		Log.e(TAG, message);
		state = State.FAILED;
		detail = message;
		Process process = serverProcess;
		serverProcess = null;
		if (process != null) {
			process.destroy();
		}
		stopAdvertising();
		releaseWakeLock();
		stopForeground(true);
		stopSelf();
	}

	@Override
	public void onDestroy() {
		// Safety net: never leave a daemon, a wake lock or an NSD
		// advertisement behind.
		stopRequested = true;
		if (serverProcess != null) {
			serverProcess.destroy();
			serverProcess = null;
		}
		stopAdvertising();
		releaseWakeLock();
		super.onDestroy();
	}

	@Override
	public IBinder onBind(Intent intent) {
		return null;
	}

	private static boolean isAlive(Process process) {
		try {
			process.exitValue();
			return false;
		} catch (IllegalThreadStateException e) {
			return true;
		}
	}

	private boolean canConnect() {
		try (Socket socket = new Socket()) {
			socket.connect(new InetSocketAddress("127.0.0.1", PORT), 500);
			return true;
		} catch (IOException e) {
			return false;
		}
	}

	/**
	 * Advertises the running server over NSD (mDNS) so a second
	 * phone can discover it from the "Join Local Game" screen
	 * instead of typing the address. Purely additive: if
	 * registration fails (an odd router, no mDNS support), hosting
	 * still works exactly as before via the typed address / QR
	 * code on the hosting screen, so failures are only logged.
	 * The advertisement lives exactly as long as the hosting:
	 * registered here, once the daemon is confirmed listening,
	 * and withdrawn by stopAdvertising() on every stop path.
	 */
	private void startAdvertising() {
		mainHandler.post(() -> {
			if (state != State.RUNNING || registrationListener != null) {
				return;
			}
			NsdManager nsd = (NsdManager) getSystemService(NSD_SERVICE);
			if (nsd == null) {
				Log.w(TAG, "NSD unavailable; hosting continues without discovery");
				return;
			}
			NsdServiceInfo info = new NsdServiceInfo();
			info.setServiceName("Wesnoth game on " + deviceLabel());
			info.setServiceType(NSD_SERVICE_TYPE);
			info.setPort(PORT);
			registrationListener = new NsdManager.RegistrationListener() {
				@Override
				public void onServiceRegistered(NsdServiceInfo serviceInfo) {
					Log.i(TAG, "Advertising for discovery as \"" + serviceInfo.getServiceName()
						+ "\" (" + NSD_SERVICE_TYPE + ")");
				}

				@Override
				public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
					Log.w(TAG, "NSD registration failed (code " + errorCode
						+ "); hosting continues without discovery");
					registrationListener = null;
				}

				@Override
				public void onServiceUnregistered(NsdServiceInfo serviceInfo) {
					Log.i(TAG, "Discovery advertisement withdrawn");
				}

				@Override
				public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
					Log.w(TAG, "NSD unregistration failed (code " + errorCode + ")");
					registrationListener = null;
				}
			};
			try {
				nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registrationListener);
			} catch (Exception e) {
				Log.w(TAG, "NSD registration threw; hosting continues without discovery", e);
				registrationListener = null;
			}
		});
	}

	/** Withdraws the NSD advertisement, if any. Safe to call on every stop path. */
	private void stopAdvertising() {
		mainHandler.post(() -> {
			NsdManager.RegistrationListener listener = registrationListener;
			registrationListener = null;
			if (listener == null) {
				return;
			}
			NsdManager nsd = (NsdManager) getSystemService(NSD_SERVICE);
			if (nsd == null) {
				return;
			}
			try {
				nsd.unregisterService(listener);
			} catch (Exception e) {
				Log.w(TAG, "NSD unregistration threw", e);
			}
		});
	}

	/**
	 * Short human-friendly label for the advertised service name.
	 * The phone's model only -- no user or account names, and the
	 * name is only ever visible on the local network, only while
	 * hosting.
	 */
	private static String deviceLabel() {
		String model = Build.MODEL;
		return (model == null || model.trim().isEmpty()) ? "Android phone" : model.trim();
	}

	private void acquireWakeLock() {
		if (wakeLock == null) {
			PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
			if (pm == null) {
				return;
			}
			wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wesnoth:wesnothd");
			wakeLock.setReferenceCounted(false);
		}
		if (!wakeLock.isHeld()) {
			wakeLock.acquire();
		}
	}

	private void releaseWakeLock() {
		if (wakeLock != null && wakeLock.isHeld()) {
			wakeLock.release();
		}
	}

	private void createNotificationChannel() {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
			NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
			if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
				NotificationChannel channel = new NotificationChannel(
					CHANNEL_ID, "Local game hosting", NotificationManager.IMPORTANCE_LOW);
				channel.setDescription("Shown while this phone hosts a local multiplayer game.");
				nm.createNotificationChannel(channel);
			}
		}
	}

	private void updateNotification() {
		NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
		if (nm != null) {
			nm.notify(NOTIFICATION_ID, buildNotification(notificationText()));
		}
	}

	private String notificationText() {
		if (state == State.RUNNING) {
			return "Hosting a Wesnoth game on port " + PORT + " - tap to stop";
		}
		return detail.isEmpty() ? "Wesnoth LAN server" : detail;
	}

	private Notification buildNotification(String text) {
		Intent openIntent = new Intent(this, HostGameActivity.class);
		openIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
		PendingIntent contentIntent = PendingIntent.getActivity(
			this, 0, openIntent,
			PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

		Intent stopIntent = new Intent(this, WesnothServerService.class);
		stopIntent.setAction(ACTION_STOP);
		PendingIntent stopPendingIntent = PendingIntent.getService(
			this, 1, stopIntent,
			PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

		Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
			? new Notification.Builder(this, CHANNEL_ID)
			: new Notification.Builder(this);
		builder.setSmallIcon(R.drawable.wesnoth_icon)
			.setContentTitle("Wesnoth LAN server")
			.setContentText(text)
			.setContentIntent(contentIntent)
			.setOngoing(true)
			.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop hosting", stopPendingIntent);
		return builder.build();
	}
}
