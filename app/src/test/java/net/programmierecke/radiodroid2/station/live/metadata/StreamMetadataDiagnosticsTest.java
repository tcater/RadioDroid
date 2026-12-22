package net.programmierecke.radiodroid2.station.live.metadata;

import org.junit.Test;

import okhttp3.HttpUrl;

import static org.junit.Assert.*;

public class StreamMetadataDiagnosticsTest {
    @Test public void onlyKnownTritonProgressiveMountsAreRecognized() {
        assertEquals("ARN_WSFMAAC", StreamMetadataDiagnostics.mount(HttpUrl.parse(
                "http://playerservices.streamtheworld.com/api/livestream-redirect/ARN_WSFMAAC.aac")));
        assertEquals("CAI_4CA", StreamMetadataDiagnostics.mount(HttpUrl.parse(
                "https://29321.live.streamtheworld.com/CAI_4CA.mp3")));
        assertNull(StreamMetadataDiagnostics.mount(HttpUrl.parse(
                "https://playerservices.streamtheworld.com/api/livestream-redirect/ARN_WSFMAAC.m3u8")));
        assertNull(StreamMetadataDiagnostics.mount(HttpUrl.parse(
                "https://playerservices.streamtheworld.com.example.org/ARN_WSFMAAC.aac")));
    }

    @Test public void metadataUsesResolvedServerAndOnlySessionParameter() {
        HttpUrl audio = HttpUrl.parse("https://1234.live.streamtheworld.com:8443/ARN_WSFMAAC.aac?other=secret");
        HttpUrl meta = StreamMetadataDiagnostics.metadataUrl(audio, "ARN_WSFMAAC", "example-id");
        assertNotNull(meta);
        assertEquals("https://1234.live.streamtheworld.com:8443/ARN_WSFMAAC_SBM?sbmid=example-id", meta.toString());
        assertNull(StreamMetadataDiagnostics.metadataUrl(audio, "CAI_4CA", "example-id"));
        assertNull(StreamMetadataDiagnostics.metadataUrl(HttpUrl.parse(
                "https://example.org/ARN_WSFMAAC.aac"), "ARN_WSFMAAC", "example-id"));
    }

    @Test public void exportedTextIsBoundedAndRemovesUrlsAndControls() {
        String result = StreamMetadataDiagnostics.clean("StreamTitle='Ad'; StreamUrl='https://example.com/token';\n");
        assertTrue(result.contains("StreamTitle='Ad'"));
        assertFalse(result.contains("example.com"));
        assertFalse(result.contains("\n"));
        char[] huge = new char[5000];
        java.util.Arrays.fill(huge, 'x');
        assertEquals(4096, StreamMetadataDiagnostics.clean(new String(huge)).length());
    }
}
