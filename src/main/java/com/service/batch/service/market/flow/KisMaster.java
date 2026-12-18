package com.service.batch.service.market.flow;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.time.LocalDate;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipInputStream;

/** KIS stocks_info/kis_kospi_code_mst.py: CP949, 21-char header, variable name and 227-char suffix. */
final class KisMaster {
    private static final int SUFFIX = 227;
    private static final int LIMIT = 4 * 1024 * 1024;

    private KisMaster() {}

    static Map<String, String> read(byte[] archive, LocalDate day) {
        try (var zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            var entry = zip.getNextEntry();
            if (entry == null || !"kospi_code.mst".equals(entry.getName())
                    || entry.getTimeLocal() == null || !entry.getTimeLocal().toLocalDate().equals(day))
                throw new IllegalStateException("Missing or stale KOSPI master for " + day);
            byte[] data = zip.readNBytes(LIMIT + 1);
            if (data.length > LIMIT || zip.getNextEntry() != null)
                throw new IllegalStateException("Unexpected KOSPI archive size or entries");
            String decoded = Charset.forName("MS949").newDecoder().decode(ByteBuffer.wrap(data)).toString();
            var members = new TreeMap<String,String>();
            for (String row : decoded.lines().toList()) {
                int tail = row.length() - SUFFIX;
                if (tail <= 21) throw new IllegalStateException("Truncated KOSPI master");
                if (!row.startsWith("ST", tail) || "123".indexOf(row.charAt(tail + 2)) < 0
                        || row.charAt(tail + 60) != 'N' || row.charAt(tail + 158) != '0') continue;
                String code = row.substring(0, 9).strip();
                String name = row.substring(21, tail).strip();
                FlowSnapshot.validateIdentity(code, name);
                if (members.put(code, name) != null) throw new IllegalStateException("Duplicate KOSPI stock");
            }
            if (members.isEmpty()) throw new IllegalStateException("Empty KOSPI master");
            return members;
        } catch (IOException e) {
            throw new IllegalStateException("Malformed KOSPI master");
        }
    }
}
