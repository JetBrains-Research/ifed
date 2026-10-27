import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

class ScanHostedMarkers {
    public static void main(String[] args) throws Exception {
        try (ZipFile archive = new ZipFile(Path.of(args[0]).toFile())) {
            Enumeration<? extends ZipEntry> entries = archive.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String content;
                try (var input = archive.getInputStream(entry)) {
                    content = new String(input.readAllBytes(), StandardCharsets.ISO_8859_1);
                }
                if (content.contains("ifed.jbf.app") || content.contains("packages.jetbrains.team")
                        || content.contains("gs://ifed-stgn-") || content.contains("gs://ifed-prod-")) {
                    throw new IllegalStateException("Hosted marker in " + entry.getName());
                }
            }
        }
    }
}
