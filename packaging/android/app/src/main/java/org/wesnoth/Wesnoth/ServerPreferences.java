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

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import android.content.Context;

/**
 * Writes the multiplayer server address into the engine's
 * preferences file, so the game starts with the Connect to Server
 * dialog already filled in with that address.
 *
 * The engine side of this contract: prefs::network_host()
 * (src/preferences/preferences.cpp) reads the top-level "host"
 * attribute of the preferences file (prefs_list::host in
 * src/preferences/preferences_list.hpp), and the connect dialog's
 * address field is bound to exactly that preference
 * (src/gui/dialogs/multiplayer/mp_connect.cpp). The engine
 * serializes string attributes quoted, so the value written here
 * is quoted the same way.
 *
 * Like InitActivity's preference seeding, this only makes sense
 * before the game process starts: the engine loads preferences
 * once at startup and rewrites the file itself afterwards. The
 * join flow runs from the launcher, ahead of the game's start,
 * which is the intended order.
 */
public final class ServerPreferences {
	private ServerPreferences() {
	}

	/**
	 * Sets the "host" preference to the given address ("192.168.1.42"
	 * or "192.168.1.42:15000"), keeping every other line of the
	 * preferences file untouched. Returns false when external
	 * storage is unavailable and the file cannot be located.
	 */
	public static boolean setNetworkHost(Context context, String address) throws IOException {
		File userDir = context.getExternalFilesDir(null);
		if (userDir == null) {
			return false;
		}
		File prefsFile = new File(userDir, "preferences");
		List<String> lines = prefsFile.exists()
			? Files.readAllLines(prefsFile.toPath())
			: new ArrayList<String>();

		StringBuilder out = new StringBuilder();
		for (String line : lines) {
			if (!isPreferenceLine(line, "host")) {
				out.append(line).append('\n');
			}
		}
		out.append("host=\"").append(escape(address)).append("\"\n");

		try (FileOutputStream stream = new FileOutputStream(prefsFile)) {
			stream.write(out.toString().getBytes(StandardCharsets.UTF_8));
		}
		return true;
	}

	/** True if the line assigns the given top-level preference key. */
	private static boolean isPreferenceLine(String line, String key) {
		String trimmed = line.trim();
		if (!trimmed.startsWith(key)) {
			return false;
		}
		int i = key.length();
		while (i < trimmed.length() && (trimmed.charAt(i) == ' ' || trimmed.charAt(i) == '\t')) {
			i++;
		}
		return i < trimmed.length() && trimmed.charAt(i) == '=';
	}

	/** Escapes a value for a quoted WML string (cf. utils::wml_escape_string). */
	private static String escape(String value) {
		return value.replace("\\", "\\\\").replace("\"", "\\\"");
	}
}
