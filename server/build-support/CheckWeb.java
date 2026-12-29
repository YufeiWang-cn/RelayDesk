import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/** JDK 17 source-file launcher. Only the Maven web profile needs a built console. */
class CheckWeb {
    public static void main(String[] args) throws IOException {
        Path web = Path.of(args[0]);
        Path dist = web.resolve("dist");
        Path index = dist.resolve("index.html");
        checkFile(index);
        var links = Pattern.compile("(?:src|href)=\"/([^\"?#]+)\"").matcher(Files.readString(index));
        boolean script = false, style = false;
        while (links.find()) {
            String name = links.group(1);
            checkFile(dist.resolve(name));
            script |= name.endsWith(".js");
            style |= name.endsWith(".css");
        }
        if (!script || !style) fail("Missing script or stylesheet in " + index);

        if (args.length == 1) {
            var built = Files.getLastModifiedTime(index);
            for (String name : new String[]{"src", "public", "index.html", "package.json", "package-lock.json", "vite.config.ts"}) {
                Path root = web.resolve(name);
                if (!Files.exists(root)) continue;
                try (var files = Files.walk(root)) {
                    for (Path file : files.filter(Files::isRegularFile).toList()) {
                        if (Files.getLastModifiedTime(file).compareTo(built) > 0) fail("Newer console source: " + file);
                    }
                }
            }
        } else {
            try (var jar = FileSystems.newFileSystem(Path.of(args[1])); var files = Files.walk(dist)) {
                Path root = jar.getPath("/BOOT-INF/classes/static");
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    Path packed = root.resolve(dist.relativize(file).toString().replace('\\', '/'));
                    if (!Files.isRegularFile(packed) || Files.mismatch(file, packed) != -1) {
                        fail("Missing or different console resource in JAR: " + packed);
                    }
                }
            }
        }
    }

    private static void checkFile(Path path) throws IOException {
        if (!Files.isRegularFile(path) || Files.size(path) == 0) fail("Missing or empty console resource: " + path);
    }

    private static void fail(String message) {
        throw new IllegalStateException(message + ". Run npm --prefix web run build before Maven -Pweb.");
    }
}
