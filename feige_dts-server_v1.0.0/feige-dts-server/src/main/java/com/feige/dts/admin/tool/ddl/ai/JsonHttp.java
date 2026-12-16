package com.feige.dts.admin.tool.ddl.ai;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 极简 JSON HTTP 客户端。
 * 使用 JDK 原生 HttpURLConnection，不引入任何第三方依赖，避免在本项目中造成依赖冲突。
 *
 * @ClassName JsonHttp
 * @Version 2.1.2
 */
public final class JsonHttp {

    private JsonHttp() {
    }

    public static String post(String url, Map<String, String> headers, String body, int timeoutMs) throws IOException {
        return send(url, "POST", headers, body, timeoutMs);
    }

    public static String get(String url, Map<String, String> headers, int timeoutMs) throws IOException {
        return send(url, "GET", headers, null, timeoutMs);
    }

    private static String send(String url, String method, Map<String, String> headers, String body, int timeoutMs)
            throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            conn.setRequestMethod(method);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setUseCaches(false);
            if (headers != null) {
                headers.forEach(conn::setRequestProperty);
            }
            if (body != null) {
                conn.setDoOutput(true);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (is == null) {
                throw new IOException("HTTP " + code + " 无响应体");
            }
            String text = readAll(is);
            if (code >= 400) {
                throw new IOException("HTTP " + code + ": " + text);
            }
            return text;
        } finally {
            conn.disconnect();
        }
    }

    private static String readAll(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        is.close();
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }
}
