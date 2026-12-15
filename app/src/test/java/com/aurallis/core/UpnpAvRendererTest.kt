package com.aurallis.core

import org.junit.Assert.*
import org.junit.Test

class UpnpAvRendererTest {
    @Test fun parsesDidlLiteMetadataAndDoubleEscapedEntities() {
        val didl = """
            &lt;DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"&gt;
              &lt;item id="1" parentID="0"&gt;
                &lt;dc:title&gt;Stellar &amp;amp; Bright&lt;/dc:title&gt;
                &lt;upnp:artist&gt;星街すいせい&lt;/upnp:artist&gt;
                &lt;upnp:album&gt;Still Still Stellar&lt;/upnp:album&gt;
                &lt;upnp:albumArtURI&gt;http://192.168.1.5:58050/art/1.jpg&lt;/upnp:albumArtURI&gt;
                &lt;res duration="0:05:01.500" protocolInfo="http-get:*:audio/flac:*"&gt;http://192.168.1.5:58050/stream/1.flac&lt;/res&gt;
              &lt;/item&gt;
            &lt;/DIDL-Lite&gt;
        """.trimIndent()

        val meta = UpnpAvRenderer.parseDidlMetadata("http://192.168.1.5:58050/stream/1.flac", didl)
        assertEquals("Stellar & Bright", meta.title)
        assertEquals("星街すいせい", meta.artist)
        assertEquals("Still Still Stellar", meta.album)
        assertEquals("http://192.168.1.5:58050/art/1.jpg", meta.artUrl)
        assertEquals("http-get:*:audio/flac:*", meta.protocolInfo)
        assertEquals(301.5, meta.durationSec, 0.01)
    }

    @Test fun formatsAndParsesUpnpTimeStrings() {
        assertEquals("00:05:01", UpnpAvRenderer.formatUpnpTime(301.2))
        assertEquals("01:02:03", UpnpAvRenderer.formatUpnpTime(3723.0))
        assertEquals(301.5, UpnpAvRenderer.parseUpnpTimeSec("00:05:01.5"), 0.01)
        assertEquals(125.0, UpnpAvRenderer.parseUpnpTimeSec("02:05"), 0.01)
    }
}
