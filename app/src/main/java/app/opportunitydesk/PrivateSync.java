package app.opportunitydesk;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.json.JSONObject;

record PrivateSync(String host, int port, byte[] fingerprint, String token) {
    static final String SECRET = "privateSync";

    static PrivateSync parse(String code) {
        String[] fields = code.trim().split("\\|", -1);
        if (fields.length != 5 || !fields[0].equals("jeevan1") ||
            !fields[1].matches("[0-9]{1,3}(?:\\.[0-9]{1,3}){3}") ||
            !fields[2].matches("[0-9]{1,5}") || !fields[3].matches("[a-f0-9]{64}") ||
            !fields[4].matches("[A-Za-z0-9_-]{43}")) {
            throw new IllegalArgumentException("Invalid pairing code.");
        }
        String[] parts = fields[1].split("\\.");
        for (String part : parts) if (Integer.parseInt(part) > 255 ||
            !Integer.toString(Integer.parseInt(part)).equals(part)) throw new IllegalArgumentException("Invalid host.");
        int first = Integer.parseInt(parts[0]);
        int second = Integer.parseInt(parts[1]);
        int port = Integer.parseInt(fields[2]);
        boolean local = first == 10 || (first == 172 && second >= 16 && second <= 31) ||
            (first == 192 && second == 168);
        if (!local || port < 1024 || port > 65535) throw new IllegalArgumentException("Use a private network.");
        byte[] digest = new byte[32];
        for (int i = 0; i < digest.length; i++) digest[i] = (byte) Integer.parseInt(fields[3].substring(i * 2, i * 2 + 2), 16);
        return new PrivateSync(fields[1], port, digest, fields[4]);
    }

    JSONObject request(JSONObject snapshot) throws Exception {
        var trust = new X509TrustManager() {
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }

            @Override public void checkClientTrusted(X509Certificate[] chain, String type) throws CertificateException {
                throw new CertificateException("Client certificates are not used.");
            }

            @Override public void checkServerTrusted(X509Certificate[] chain, String type) throws CertificateException {
                if (chain == null || chain.length == 0) throw new CertificateException("Missing Jeevan certificate.");
                chain[0].checkValidity();
                try {
                    var digest = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                    if (!MessageDigest.isEqual(digest, fingerprint)) throw new CertificateException("This is not the paired Mac.");
                } catch (java.security.NoSuchAlgorithmException error) {
                    throw new CertificateException(error);
                }
            }
        };
        var ssl = SSLContext.getInstance("TLS");
        ssl.init(null, new TrustManager[]{trust}, null);
        var address = new URL("https", host, port, "/sync");
        var connection = (HttpsURLConnection) address.openConnection(java.net.Proxy.NO_PROXY);
        connection.setSSLSocketFactory(ssl.getSocketFactory());
        // The pairing code binds this literal LAN address to one exact certificate.
        connection.setHostnameVerifier((name, session) -> host.equals(name));
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(4_000);
        connection.setReadTimeout(8_000);
        connection.setRequestProperty("Authorization", "Bearer " + token);
        try {
            if (snapshot != null) {
                byte[] bytes = snapshot.toString().getBytes(StandardCharsets.UTF_8);
                if (bytes.length > 2 * 1024 * 1024) throw new IOException("The private plan is too large.");
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(bytes.length);
                connection.setRequestProperty("Content-Type", "application/json");
                try (var output = connection.getOutputStream()) { output.write(bytes); }
            }
            if (connection.getResponseCode() != 200) throw new IOException("Could not reach your Jeevan account.");
            try (var input = connection.getInputStream()) { return Handoff.read(input); }
        } finally {
            connection.disconnect();
        }
    }
}
