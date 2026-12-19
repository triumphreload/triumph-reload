package com.triumphinteractive.reload.verification;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public final class PublicationPrivacyChecker {
    private static final List<Pattern> FORBIDDEN = List.of(
        Pattern.compile("(?i)(?:(?<![A-Z])[A-Z]:[\\\\/](?:Users|home)[\\\\/][^\\\\/\\r\\n]+|/(?:home|Users)/[^/\\r\\n]+)"),
        Pattern.compile("(?im)\\b(?:USERNAME|USERPROFILE|HOME|COMPUTERNAME|MACHINENAME|HOSTNAME)\\s*[=:]"),
        Pattern.compile("(?i)(?<![A-Z])[A-Z]:[\\\\/][^\\r\\n]*triumph-reload(?:[\\\\/]|$)"),
        Pattern.compile("(?i)(?<![A-Z])[A-Z]:[\\\\/][^\\r\\n]*[\\\\/]jbr[\\\\/]"),
        Pattern.compile("(?i)(?<![A-Z])[A-Z]:[\\\\/](?:Program Files|ProgramData)[\\\\/][^\\r\\n]*PowerShell[\\\\/]"),
        Pattern.compile("(?i)(?<!\\$)\\b(?:PASSWORD|TOKEN|SECRET|API[_-]?(?:KEY|TOKEN)|ACCESS[_-]?KEY)\\s*[=:]\\s*\\S+"),
        Pattern.compile("-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----")
    );
    private static final Pattern MARKDOWN_LINK = Pattern.compile("\\[[^]]+]\\(([^)]+)\\)");
    private final TrackedFileLister trackedFiles;

    public PublicationPrivacyChecker(TrackedFileLister trackedFiles) {
        this.trackedFiles = trackedFiles;
    }

    public List<String> findings(Path repositoryRoot) throws IOException {
        Path root = repositoryRoot.toRealPath();
        ArrayList<String> findings = new ArrayList<>();
        Set<Path> tracked = new HashSet<>(trackedFiles.list(root));
        for (Path relative : tracked) {
            Path path = root.resolve(relative).normalize();
            if (!path.startsWith(root) || !Files.isRegularFile(path)) {
                continue;
            }
            Path real = path.toRealPath();
            if (!real.startsWith(root)) {
                findings.add(relative + " tracked publication file escapes repository");
            } else if (isScannable(relative)) {
                scan(root, real, findings);
            }
        }
        validateManifestLinks(root, tracked, findings);
        return List.copyOf(findings);
    }

    private static boolean isScannable(Path relative) {
        String path = relative.toString().replace('\\', '/');
        return path.endsWith(".ps1") || path.endsWith(".md") || path.matches("verification/results/.*\\.(txt|csv)");
    }

    private static void scan(Path root, Path path, List<String> findings) throws IOException {
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        for (int index = 0; index < lines.size(); index++) {
            for (Pattern pattern : FORBIDDEN) {
                if (pattern.matcher(lines.get(index)).find()) {
                    findings.add(root.relativize(path) + ":" + (index + 1) + " forbidden local publication data");
                }
            }
        }
    }

    private static void validateManifestLinks(Path root, Set<Path> tracked, List<String> findings) throws IOException {
        Path manifest = root.resolve("verification/results/README.md");
        if (!tracked.contains(Path.of("verification/results/README.md")) || !Files.isRegularFile(manifest)) {
            findings.add("verification/results/README.md missing manifest");
            return;
        }
        List<String> lines = Files.readAllLines(manifest, StandardCharsets.UTF_8);
        for (int index = 0; index < lines.size(); index++) {
            var matches = MARKDOWN_LINK.matcher(lines.get(index));
            while (matches.find()) {
                String target = matches.group(1).trim();
                if (target.matches("(?i)^(?:[a-z][a-z0-9+.-]*:|#).*") || target.startsWith("//")) {
                    continue;
                }
                Path resolved = manifest.getParent().resolve(target.split("#", 2)[0]).normalize();
                if (!resolved.startsWith(root) || !Files.isRegularFile(resolved)) {
                    findings.add("verification/results/README.md:" + (index + 1) + " missing manifest link " + target);
                    continue;
                }
                Path real = resolved.toRealPath();
                Path relative = root.relativize(resolved);
                if (!real.startsWith(root)) {
                    findings.add("verification/results/README.md:" + (index + 1) + " manifest link escapes repository");
                } else if (!tracked.contains(relative) || !tracked.contains(root.relativize(real))) {
                    findings.add("verification/results/README.md:" + (index + 1) + " manifest link is not tracked");
                }
            }
        }
    }
}

