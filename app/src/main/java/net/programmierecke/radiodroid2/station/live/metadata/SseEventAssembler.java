package net.programmierecke.radiodroid2.station.live.metadata;

/** Assemble complete SSE data frames, including pretty-printed multi-line JSON. */
final class SseEventAssembler {
    private static final int MAX_EVENT_CHARS = 65536;
    private final StringBuilder data = new StringBuilder();
    private boolean overflow;

    String accept(String line) {
        if (line.isEmpty()) {
            String complete = !overflow && data.length() > 0 ? data.substring(0, data.length() - 1) : null;
            data.setLength(0);
            overflow = false;
            return complete;
        }
        if (overflow) return null;
        int colon = line.indexOf(':');
        String field = colon >= 0 ? line.substring(0, colon) : line;
        if (!"data".equals(field)) return null;
        String value = colon < 0 ? "" : line.substring(colon + 1);
        if (value.startsWith(" ")) value = value.substring(1);
        if (data.length() + value.length() + 1 > MAX_EVENT_CHARS) {
            overflow = true;
            data.setLength(0);
            return null;
        }
        data.append(value).append('\n');
        return null;
    }
}
