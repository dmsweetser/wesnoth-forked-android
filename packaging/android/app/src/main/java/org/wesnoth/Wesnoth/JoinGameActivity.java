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

import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import android.app.Activity;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.util.Log;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * The "Join Local Game" screen (LAN auto-detect, the Stage 3
 * follow-up). While this screen is open -- and only while it is
 * open -- the phone browses NSD (mDNS) for games advertised by
 * hosting phones (WesnothServerService.NSD_SERVICE_TYPE) and
 * lists each one as it appears and disappears.
 *
 * Picking a game (or typing an address below and pressing
 * Connect) writes the address into the engine's "host"
 * preference via ServerPreferences, so when the game is started
 * its Connect to Server dialog is already filled in with that
 * address; the player just presses Connect there. The manual
 * entry keeps the old typed flow available unchanged, so this
 * screen is a strict upgrade of it.
 *
 * Discovery never runs in the background: it starts in
 * onResume(), stops in onPause(), and the WifiManager multicast
 * lock taken for reliable mDNS reception is released with it.
 */
public class JoinGameActivity extends Activity {
	private static final String TAG = "JoinGameActivity";

	private TextView statusView;
	private EditText addressField;
	private ArrayAdapter<String> listAdapter;

	private NsdManager nsdManager;
	private NsdManager.DiscoveryListener discoveryListener;
	private WifiManager.MulticastLock multicastLock;
	private boolean discovering = false;
	private boolean discoveryFailed = false;

	/** Resolved hosts, in the order they were found. Guarded by itself. */
	private final List<NsdServiceInfo> hosts = new ArrayList<>();
	/**
	 * Names reported lost while a resolve for them was still in
	 * flight, so a late resolve cannot resurrect a dead host.
	 * A fresh onServiceFound clears the name again. Guarded by hosts.
	 */
	private final java.util.Set<String> lostNames = new java.util.HashSet<>();
	/** Pending NSD resolves; the platform wants these serialized. Guarded by itself. */
	private final Queue<NsdServiceInfo> resolveQueue = new ArrayDeque<>();
	private boolean resolving = false;

	private final NsdManager.ResolveListener resolveListener = new NsdManager.ResolveListener() {
		@Override
		public void onServiceResolved(NsdServiceInfo serviceInfo) {
			addHost(serviceInfo);
			resolveNext();
		}

		@Override
		public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
			Log.w(TAG, "Could not resolve " + serviceInfo.getServiceName() + " (code " + errorCode + ")");
			resolveNext();
		}
	};

	@Override
	protected void onCreate(Bundle savedState) {
		super.onCreate(savedState);
		setContentView(R.layout.activity_join);

		statusView = findViewById(R.id.join_status);
		addressField = findViewById(R.id.join_address);

		ListView listView = findViewById(R.id.join_list);
		listAdapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, new ArrayList<String>());
		listView.setAdapter(listAdapter);
		listView.setOnItemClickListener((parent, view, position, id) -> {
			NsdServiceInfo host;
			synchronized (hosts) {
				if (position < 0 || position >= hosts.size()) {
					return;
				}
				host = hosts.get(position);
			}
			InetAddress address = host.getHost();
			if (address == null) {
				Toast.makeText(this, "That game has no address (yet).", Toast.LENGTH_SHORT).show();
				return;
			}
			connectTo(address.getHostAddress() + ":" + host.getPort());
		});

		Button connectButton = findViewById(R.id.join_connect);
		connectButton.setOnClickListener(e -> {
			String address = addressField.getText().toString().trim();
			if (address.isEmpty()) {
				Toast.makeText(this, "Type the host's address first (for example 192.168.1.42).",
					Toast.LENGTH_SHORT).show();
				return;
			}
			connectTo(address);
		});

		Button backButton = findViewById(R.id.join_back);
		backButton.setOnClickListener(e -> finish());

		nsdManager = (NsdManager) getSystemService(NSD_SERVICE);
		updateStatus();
	}

	@Override
	protected void onResume() {
		super.onResume();
		startDiscovery();
	}

	@Override
	protected void onPause() {
		stopDiscovery();
		super.onPause();
	}

	// ------------------------------------------------------------ connect --

	/**
	 * Hands the chosen address to the game (via its "host"
	 * preference) and returns to the launcher, from where the
	 * game is started as usual.
	 */
	private void connectTo(String address) {
		stopDiscovery();
		boolean saved;
		try {
			saved = ServerPreferences.setNetworkHost(this, address);
		} catch (IOException e) {
			Log.e(TAG, "Could not write the server address preference", e);
			saved = false;
		}
		if (saved) {
			Toast.makeText(this, "Server set to " + address + ". Tap to start, then in the "
				+ "game choose Multiplayer and press Connect.", Toast.LENGTH_LONG).show();
		} else {
			Toast.makeText(this, "Could not save that address. You can still type it in "
				+ "the game's Multiplayer screen.", Toast.LENGTH_LONG).show();
		}
		finish();
	}

	// ---------------------------------------------------------- discovery --

	private void startDiscovery() {
		if (discovering) {
			return;
		}
		if (nsdManager == null) {
			discoveryFailed = true;
			updateStatus();
			return;
		}
		acquireMulticastLock();
		if (discoveryListener == null) {
			discoveryListener = makeDiscoveryListener();
		}
		// Every foregrounding browses afresh: hosts seen by a
		// previous visit may be gone by now, and mDNS re-reports
		// the live ones within moments.
		synchronized (hosts) {
			hosts.clear();
			lostNames.clear();
		}
		synchronized (resolveQueue) {
			resolveQueue.clear();
		}
		refreshList();
		discovering = true;
		try {
			nsdManager.discoverServices(
				WesnothServerService.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener);
		} catch (Exception e) {
			Log.e(TAG, "discoverServices threw", e);
			discovering = false;
			discoveryFailed = true;
			releaseMulticastLock();
			updateStatus();
		}
	}

	private void stopDiscovery() {
		if (nsdManager != null && discoveryListener != null && discovering) {
			try {
				nsdManager.stopServiceDiscovery(discoveryListener);
			} catch (Exception e) {
				Log.w(TAG, "stopServiceDiscovery threw", e);
			}
		}
		discovering = false;
		synchronized (resolveQueue) {
			resolveQueue.clear();
		}
		releaseMulticastLock();
	}

	private NsdManager.DiscoveryListener makeDiscoveryListener() {
		return new NsdManager.DiscoveryListener() {
			@Override
			public void onDiscoveryStarted(String serviceType) {
				Log.i(TAG, "Discovery started for " + serviceType);
			}

			@Override
			public void onServiceFound(NsdServiceInfo serviceInfo) {
				synchronized (hosts) {
					lostNames.remove(serviceInfo.getServiceName());
				}
				queueResolve(serviceInfo);
			}

			@Override
			public void onServiceLost(NsdServiceInfo serviceInfo) {
				removeHost(serviceInfo.getServiceName());
			}

			@Override
			public void onDiscoveryStopped(String serviceType) {
				Log.i(TAG, "Discovery stopped for " + serviceType);
			}

			@Override
			public void onStartDiscoveryFailed(String serviceType, int errorCode) {
				Log.e(TAG, "Discovery start failed (code " + errorCode + ")");
				discoveryFailed = true;
				// The platform asks for a matching stop call to
				// clear its state after a failed start;
				// stopDiscovery() issues it (discovering is still
				// true here) and releases the multicast lock.
				stopDiscovery();
				updateStatus();
			}

			@Override
			public void onStopDiscoveryFailed(String serviceType, int errorCode) {
				Log.w(TAG, "Discovery stop failed (code " + errorCode + ")");
			}
		};
	}

	// ------------------------------------------------------------- resolves --

	private void queueResolve(NsdServiceInfo serviceInfo) {
		synchronized (resolveQueue) {
			resolveQueue.add(serviceInfo);
			if (resolving) {
				return;
			}
			resolving = true;
		}
		resolveNext();
	}

	/** Resolves the next queued service, if any. Called with no lock held. */
	private void resolveNext() {
		NsdServiceInfo next;
		synchronized (resolveQueue) {
			next = resolveQueue.poll();
			if (next == null) {
				resolving = false;
				return;
			}
		}
		try {
			nsdManager.resolveService(next, resolveListener);
		} catch (Exception e) {
			Log.w(TAG, "resolveService threw for " + next.getServiceName(), e);
			resolveNext();
		}
	}

	// ---------------------------------------------------------------- hosts --

	private void addHost(NsdServiceInfo serviceInfo) {
		synchronized (hosts) {
			if (lostNames.contains(serviceInfo.getServiceName())) {
				// Lost again while its resolve was in flight.
				return;
			}
			for (NsdServiceInfo existing : hosts) {
				if (existing.getServiceName().equals(serviceInfo.getServiceName())) {
					return;
				}
			}
			hosts.add(serviceInfo);
		}
		refreshList();
	}

	private void removeHost(String serviceName) {
		boolean removed = false;
		synchronized (hosts) {
			lostNames.add(serviceName);
			java.util.Iterator<NsdServiceInfo> it = hosts.iterator();
			while (it.hasNext()) {
				if (it.next().getServiceName().equals(serviceName)) {
					it.remove();
					removed = true;
				}
			}
		}
		if (removed) {
			refreshList();
		}
	}

	private void refreshList() {
		List<String> labels = new ArrayList<>();
		synchronized (hosts) {
			for (NsdServiceInfo host : hosts) {
				InetAddress address = host.getHost();
				String where = (address == null)
					? "address unknown"
					: address.getHostAddress() + ":" + host.getPort();
				labels.add(host.getServiceName() + "\n" + where);
			}
		}
		runOnUiThread(() -> {
			listAdapter.clear();
			listAdapter.addAll(labels);
			listAdapter.notifyDataSetChanged();
			updateStatus();
		});
	}

	private void updateStatus() {
		int count;
		synchronized (hosts) {
			count = hosts.size();
		}
		if (discoveryFailed) {
			statusView.setText("Discovery could not start on this Wi-Fi. "
				+ "You can still join by address below.");
		} else if (count == 0) {
			statusView.setText("No hosted games found on this Wi-Fi yet — "
				+ "check you're on the same network, or join by address instead");
		} else {
			statusView.setText("Tap a game to join it:");
		}
	}

	// --------------------------------------------------------- multicast lock --

	/**
	 * mDNS packets are multicast; many phones filter them out
	 * unless an app holds a multicast lock. The lock is held only
	 * while this screen is open (startDiscovery/stopDiscovery
	 * pair) and never in the background.
	 */
	private void acquireMulticastLock() {
		if (multicastLock == null) {
			WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
			if (wifi == null) {
				return;
			}
			multicastLock = wifi.createMulticastLock("wesnoth:nsd-discovery");
			multicastLock.setReferenceCounted(false);
		}
		if (!multicastLock.isHeld()) {
			multicastLock.acquire();
		}
	}

	private void releaseMulticastLock() {
		if (multicastLock != null && multicastLock.isHeld()) {
			multicastLock.release();
		}
	}
}
