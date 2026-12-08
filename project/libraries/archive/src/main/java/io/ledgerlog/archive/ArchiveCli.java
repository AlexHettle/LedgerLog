package io.ledgerlog.archive;

import io.ledgerlog.crypto.CanonicalJsonSerializer;
import java.io.*;
import java.nio.file.*;
import java.util.*;

public final class ArchiveCli {
    private ArchiveCli() {}
    public static void main(String[] args) { System.exit(run(args, System.out, System.err)); }

    static int run(String[] args, PrintStream out, PrintStream err) {
        var files = new HashMap<String,Path>();
        if (args.length == 7 && args[0].equals("verify")) {
            for (int i=1; i<args.length; i+=2) files.put(args[i], Path.of(args[i+1]));
        }
        if (!files.keySet().equals(Set.of("--archive","--trusted-keys","--checkpoints"))) {
            err.println("Usage: verify --archive segment.zip --trusted-keys public-keys.json --checkpoints independent-receipt.json");
            return 2;
        }
        try {
            var keys = ArchiveBundle.Keys.read(CanonicalJsonSerializer.parseProtocolObject(read(files.get("--trusted-keys"), 16384)));
            var receipt = CanonicalJsonSerializer.parseProtocolObject(read(files.get("--checkpoints"), ArchiveBundle.CONTROL_BYTES));
            var result = ArchiveBundle.verify(read(files.get("--archive"), ArchiveBundle.ZIP_BYTES), keys, receipt);
            out.printf("VERIFIED %s sequences %d..%d, final SHA-256 %s%n", result.range().scope(),
                    result.range().first(), result.range().last(), result.head().hash());
            return 0;
        } catch (IOException | RuntimeException e) {
            err.println("ARCHIVE_MISMATCH: " + e.getMessage());
            return 1;
        }
    }
    private static byte[] read(Path file, int limit) throws IOException {
        try (var stream = Files.newInputStream(file)) {
            byte[] bytes = stream.readNBytes(limit+1);
            if (bytes.length > limit) throw new IOException("Input exceeds size limit");
            return bytes;
        }
    }
}
