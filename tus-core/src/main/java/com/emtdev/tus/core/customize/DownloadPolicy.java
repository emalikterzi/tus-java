package com.emtdev.tus.core.customize;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.upload.UploadInfo;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Enables downloads ({@code GET} on an upload URL) and decides how a complete upload is served.
 * Downloads are not part of tus and are off unless a policy is set on the server builder; the store
 * must implement {@code DownloadSupport}. Authorization goes through
 * {@code TusInterceptor.authorize(context, DOWNLOAD, upload)}.
 */
@FunctionalInterface
public interface DownloadPolicy {

    /** {@code Content-Type} and {@code Content-Disposition} for the upload. */
    DownloadHeaders headers(TusRequestContext context, UploadInfo upload);

    record DownloadHeaders(String contentType, String contentDisposition) {
        public DownloadHeaders {
            Objects.requireNonNull(contentType, "contentType");
            Objects.requireNonNull(contentDisposition, "contentDisposition");
        }
    }

    /**
     * tusd's rules: the type comes from the {@code filetype} metadata when it is a well-formed media
     * type; only types that browsers render safely are shown {@code inline} (plain text, common
     * images, audio and video), everything else (HTML, SVG, PDF, unknown) is forced to download as an
     * {@code attachment}, so uploaded content cannot run scripts on this origin. The {@code filename}
     * metadata names the file. Responses also carry {@code X-Content-Type-Options: nosniff}.
     */
    static DownloadPolicy safeDefaults() {
        Set<String> inline = Set.of("text/plain", "image/png", "image/jpeg", "image/gif", "image/bmp", "image/webp",
                "audio/wave", "audio/wav", "audio/x-wav", "audio/x-pn-wav", "audio/webm", "audio/ogg", "audio/mpeg",
                "video/mp4", "video/webm", "video/ogg");
        Pattern mediaType = Pattern.compile("[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]{0,126}/[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]{0,126}");
        return (context, upload) -> {
            String filetype = upload.metadata().string("filetype").map(String::strip).orElse("");
            String base = filetype.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            boolean wellFormed = mediaType.matcher(base).matches();
            String contentType = wellFormed ? base : "application/octet-stream";
            String disposition = wellFormed && inline.contains(base) ? "inline" : "attachment";
            String filename = upload.metadata().string("filename").map(DownloadPolicy::safeFilename).orElse("");
            if (!filename.isEmpty()) {
                disposition += "; filename=\"" + filename + "\"; filename*=UTF-8''"
                        + java.net.URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
            }
            return new DownloadHeaders(contentType, disposition);
        };
    }

    /** Printable ASCII without quotes, backslashes or path separators. */
    private static String safeFilename(String name) {
        StringBuilder safe = new StringBuilder();
        for (char c : name.toCharArray()) {
            safe.append(c >= 0x20 && c < 0x7f && c != '"' && c != '\\' && c != '/' ? c : '_');
        }
        return safe.length() > 200 ? safe.substring(0, 200) : safe.toString();
    }
}
