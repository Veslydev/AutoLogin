package dev.vesly.autologin;

import java.util.UUID;

/** Derived only from the original Zenith client session, before looking up any configured profile. */
record LocalIdentity(ProfileKey original, ProfileKey offline) {
    static LocalIdentity capture(UUID uuid, String name, boolean offlineAuthentication, ProfileKey.Endpoint endpoint) {
        var original = new ProfileKey(uuid, endpoint);
        if (!offlineAuthentication || name == null || !name.matches("[A-Za-z0-9_]{3,16}")) {
            return new LocalIdentity(original, null);
        }
        return new LocalIdentity(original, new ProfileKey("offline:" + name, endpoint));
    }
}
