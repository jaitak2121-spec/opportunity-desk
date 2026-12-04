package app.opportunitydesk;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

record SharedProfile(String name, JSONArray embeddings) {
    static final String FIELD = "encryptedProfileV1";
    private static final String MODEL = "campplus-53cab20b";
    private static final int NONCE_BYTES = 12;
    private static final int MAX_ENCODED = 32_768;

    static String newCode() {
        byte[] key = new byte[16];
        new SecureRandom().nextBytes(key);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(key);
    }

    String seal(String code) throws GeneralSecurityException, JSONException {
        validate();
        var payload = new JSONObject().put("name", name).put("model", MODEL).put("embeddings", embeddings);
        byte[] nonce = new byte[NONCE_BYTES];
        new SecureRandom().nextBytes(nonce);
        byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, code, nonce)
            .doFinal(payload.toString().getBytes(StandardCharsets.UTF_8));
        byte[] combined = Arrays.copyOf(nonce, nonce.length + encrypted.length);
        System.arraycopy(encrypted, 0, combined, nonce.length, encrypted.length);
        return Base64.getEncoder().encodeToString(combined);
    }

    static SharedProfile open(String encoded, String code) throws GeneralSecurityException, JSONException {
        if (encoded.length() > MAX_ENCODED) throw new GeneralSecurityException("Profile is too large.");
        byte[] combined = Base64.getDecoder().decode(encoded);
        if (combined.length <= NONCE_BYTES + 16) throw new GeneralSecurityException("Incomplete profile.");
        byte[] plain = cipher(Cipher.DECRYPT_MODE, code, Arrays.copyOf(combined, NONCE_BYTES))
            .doFinal(combined, NONCE_BYTES, combined.length - NONCE_BYTES);
        var payload = new JSONObject(new String(plain, StandardCharsets.UTF_8));
        if (!MODEL.equals(payload.opt("model")) || !(payload.opt("name") instanceof String name)) {
            throw new GeneralSecurityException("Unsupported profile.");
        }
        var profile = new SharedProfile(name, payload.getJSONArray("embeddings"));
        profile.validate();
        return profile;
    }

    private static Cipher cipher(int mode, String code, byte[] nonce) throws GeneralSecurityException {
        byte[] key = Base64.getUrlDecoder().decode(code.trim());
        if (key.length != 16) throw new GeneralSecurityException("Invalid transfer code.");
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        return cipher;
    }

    private void validate() throws GeneralSecurityException, JSONException {
        if (name.trim().isEmpty() || name.length() > 60 || embeddings.length() != 3) {
            throw new GeneralSecurityException("Enter a name and enroll your voice first.");
        }
        for (int i = 0; i < embeddings.length(); i++) {
            var row = embeddings.getJSONArray(i);
            double norm = 0;
            if (row.length() != 192) throw new GeneralSecurityException("Unsupported voice profile.");
            for (int j = 0; j < row.length(); j++) {
                if (!(row.get(j) instanceof Number number)) throw new GeneralSecurityException("Invalid voice sample.");
                double value = number.floatValue();
                norm += value * value;
            }
            if (!Double.isFinite(norm) || norm <= 0) throw new GeneralSecurityException("Invalid voice sample.");
        }
    }
}
