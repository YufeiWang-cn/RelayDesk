import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

/** JDK 17 source-file launcher. Only the Maven web profile needs a built console. */
class CheckWeb {
    private static final String MANIFEST = "dist/.relaydesk.sha256";

    public static void main(String[] args) throws IOException, NoSuchAlgorithmException {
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

        checkFile(web.resolve(MANIFEST));
        var saved = Files.readAllLines(web.resolve(MANIFEST));
        var inputs = Files.readAllLines(web.resolve("build-inputs.txt"));
        if (saved.size() != 2 || !saved.get(0).equals(digest(web, inputs))) fail("Console source differs from build");
        if (!saved.get(1).equals(digest(web, List.of("dist")))) fail("Console output differs from build");

        if (args.length > 1) {
            try (var jar = FileSystems.newFileSystem(Path.of(args[1]))) {
                Path root = jar.getPath("/BOOT-INF/classes/static");
                var assets = files(web, List.of("dist"));
                try (var packed = Files.walk(root)) {
                    if (packed.filter(Files::isRegularFile).count() != assets.size()) fail("Unexpected JAR asset count");
                }
                for (String name : assets) {
                    Path packed = root.resolve(name.substring("dist/".length()));
                    if (!Files.isRegularFile(packed) || Files.mismatch(web.resolve(name), packed) != -1) {
                        fail("Missing or different console resource in JAR: " + name);
                    }
                }
            }
        }
    }

    private static List<String> files(Path web, List<String> roots) throws IOException {
        var names = new ArrayList<String>();
        for (String name : roots) {
            Path root = web.resolve(name);
            if (!Files.exists(root)) continue;
            try (var paths = Files.walk(root)) {
                paths.filter(Files::isRegularFile).map(path -> web.relativize(path).toString().replace('\\', '/'))
                        .filter(path -> !path.equals(MANIFEST)).forEach(names::add);
            }
        }
        names.sort(String::compareTo);
        return names;
    }

    private static String digest(Path web, List<String> roots) throws IOException, NoSuchAlgorithmException {
        var all = MessageDigest.getInstance("SHA-256");
        var content = MessageDigest.getInstance("SHA-256");
        for (var name : files(web, roots)) {
            all.update(name.getBytes(StandardCharsets.UTF_8));
            all.update((byte) 0);
            all.update(content.digest(Files.readAllBytes(web.resolve(name))));
        }
        return HexFormat.of().formatHex(all.digest());
    }

    private static void checkFile(Path path) throws IOException {
        if (!Files.isRegularFile(path) || Files.size(path) == 0) fail("Missing or empty console resource: " + path);
    }

    private static void fail(String message) {
        throw new IllegalStateException(message + ". Run npm --prefix web run build before Maven -Pweb.");
    }
}
