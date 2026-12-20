package org.gradle.wrapper;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Minimal bootstrap that downloads a pinned Gradle distribution and verifies SHA-256. */
public final class GradleWrapperMain {
    private GradleWrapperMain() {}

    public static void main(String[] args) throws Exception {
        Path projectDir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        Path propertiesFile = projectDir.resolve("gradle/wrapper/gradle-wrapper.properties");
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(propertiesFile)) {
            properties.load(input);
        }

        String distributionUrl = properties.getProperty("distributionUrl");
        if (distributionUrl == null || distributionUrl.isBlank()) {
            throw new IllegalStateException("distributionUrl is missing in gradle-wrapper.properties");
        }
        if (!distributionUrl.startsWith("https://services.gradle.org/distributions/")) {
            throw new IllegalStateException("Only the official HTTPS Gradle distribution host is allowed");
        }

        String expectedSha256 = properties.getProperty("distributionSha256Sum", "").trim();
        if (expectedSha256.isEmpty()) {
            throw new IllegalStateException("distributionSha256Sum is required to verify the Gradle download");
        }

        String fileName = distributionUrl.substring(distributionUrl.lastIndexOf('/') + 1);
        String distributionName = fileName.replace("-bin.zip", "").replace("-all.zip", "");
        String gradleUserHome = System.getenv("GRADLE_USER_HOME");
        Path userHome = gradleUserHome == null || gradleUserHome.isBlank()
                ? Path.of(System.getProperty("user.home"), ".gradle")
                : Path.of(gradleUserHome);
        Path installParent = userHome.resolve("wrapper/dists").resolve(fileName.replace(".zip", ""))
                .resolve("wrist-reader-bootstrap");
        Path installDir = installParent.resolve(distributionName);
        Path gradleExecutable = installDir.resolve("bin").resolve(isWindows() ? "gradle.bat" : "gradle");

        if (!Files.isRegularFile(gradleExecutable)) {
            Files.createDirectories(installParent);
            Path archive = installParent.resolve(fileName);
            download(distributionUrl, archive);
            String actualSha256 = sha256(archive);
            if (!MessageDigest.isEqual(
                    expectedSha256.toLowerCase().getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                    actualSha256.getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
                Files.deleteIfExists(archive);
                throw new SecurityException("Gradle distribution SHA-256 mismatch; refusing to execute it");
            }
            unzip(archive, installParent);
            Files.deleteIfExists(archive);
            if (!Files.isRegularFile(gradleExecutable)) {
                throw new IllegalStateException("Gradle distribution did not contain " + gradleExecutable);
            }
            if (!isWindows()) gradleExecutable.toFile().setExecutable(true);
        }

        List<String> command = new ArrayList<>();
        if (isWindows()) {
            command.add("cmd.exe");
            command.add("/c");
        }
        command.add(gradleExecutable.toString());
        for (String arg : args) command.add(arg);
        Process process = new ProcessBuilder(command).directory(projectDir.toFile()).inheritIO().start();
        System.exit(process.waitFor());
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = input.read(buffer)) >= 0) {
                if (count > 0) digest.update(buffer, 0, count);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void download(String url, Path destination) throws Exception {
        Files.createDirectories(destination.getParent());
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setInstanceFollowRedirects(true);
        connection.setConnectTimeout(20_000);
        connection.setReadTimeout(60_000);
        connection.setRequestProperty("User-Agent", "WristReader-Gradle-Bootstrap");
        int status = connection.getResponseCode();
        if (status < 200 || status >= 300) {
            throw new IllegalStateException("Could not download Gradle distribution (HTTP " + status + ")");
        }
        try (InputStream input = connection.getInputStream()) {
            Files.copy(input, destination, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            connection.disconnect();
        }
    }

    private static void unzip(Path archive, Path destination) throws Exception {
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(archive))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                Path target = destination.resolve(entry.getName()).normalize();
                if (!target.startsWith(destination.normalize())) {
                    throw new IllegalStateException("Invalid path in Gradle distribution");
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    try (OutputStream output = Files.newOutputStream(target)) {
                        zip.transferTo(output);
                    }
                }
                zip.closeEntry();
            }
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }
}
