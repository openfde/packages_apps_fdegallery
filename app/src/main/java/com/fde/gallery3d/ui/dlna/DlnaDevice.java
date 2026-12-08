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

/**
 * A DLNA / UPnP digital media renderer discovered on the local network.
 *
 * <p>Only devices exposing an AVTransport service (i.e. renderers that can play
 * a pushed URI, such as TVs / projectors / smart boxes) carry a usable
 * {@link #getAvControlUrl()} and are reported to the UI.</p>
 */
public final class DlnaDevice {

    /** UPnP device type of a digital media renderer. */
    public static final String TYPE_MEDIA_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1";
    /** UPnP device type of a digital media server. */
    public static final String TYPE_MEDIA_SERVER = "urn:schemas-upnp-org:device:MediaServer:1";

    private final String udn;
    private final String friendlyName;
    private final String modelName;
    private final String deviceType;
    private final String location;
    private final String iconUrl;
    private final String avControlUrl;
    private final String rcControlUrl;
    private final String avServiceType;
    private final String rcServiceType;
    private final String st;

    public DlnaDevice(String udn, String friendlyName, String modelName, String deviceType,
                      String location, String iconUrl, String avControlUrl, String rcControlUrl,
                      String avServiceType, String rcServiceType, String st) {
        this.udn = udn;
        this.friendlyName = friendlyName == null ? "" : friendlyName;
        this.modelName = modelName == null ? "" : modelName;
        this.deviceType = deviceType == null ? "" : deviceType;
        this.location = location == null ? "" : location;
        this.iconUrl = iconUrl == null ? "" : iconUrl;
        this.avControlUrl = avControlUrl == null ? "" : avControlUrl;
        this.rcControlUrl = rcControlUrl == null ? "" : rcControlUrl;
        this.avServiceType = avServiceType == null ? "" : avServiceType;
        this.rcServiceType = rcServiceType == null ? "" : rcServiceType;
        this.st = st == null ? "" : st;
    }

    /** Unique device name (uuid:...). */
    public String getUdn() { return udn; }

    /** Human readable name shown to the user, e.g. "Sony BRAVIA 2026". */
    public String getFriendlyName() { return friendlyName; }

    /** Model name supplied by the device, may be empty. */
    public String getModelName() { return modelName; }

    /** Device type URN, e.g. MediaRenderer:1. */
    public String getDeviceType() { return deviceType; }

    /** Absolute URL of the UPnP device description document. */
    public String getLocation() { return location; }

    /** Absolute URL of the device icon (may be empty). */
    public String getIconUrl() { return iconUrl; }

    /** Absolute AVTransport control URL, empty if the device has none. */
    public String getAvControlUrl() { return avControlUrl; }

    /** Absolute RenderingControl control URL, may be empty (volume control). */
    public String getRenderingControlUrl() { return rcControlUrl; }

    /** Service type of the AVTransport service. */
    public String getAvServiceType() { return avServiceType; }

    /** Service type of the RenderingControl service. */
    public String getRenderingControlServiceType() { return rcServiceType; }

    /** Search target (ST) that matched during SSDP discovery. */
    public String getSearchTarget() { return st; }

    /** Whether this device can actually receive and play a pushed URI. */
    public boolean isPlayable() {
        return !avControlUrl.isEmpty();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof DlnaDevice)) return false;
        DlnaDevice that = (DlnaDevice) o;
        return udn != null && udn.equals(that.udn) || location.equals(that.location);
    }

    @Override
    public int hashCode() {
        return udn != null ? udn.hashCode() : location.hashCode();
    }

    @Override
    public String toString() {
        return "DlnaDevice{" + friendlyName + ", model=" + modelName
                + ", avControl=" + avControlUrl + "}";
    }
}
