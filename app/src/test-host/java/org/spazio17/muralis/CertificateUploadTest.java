/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class CertificateUploadTest {

    public static void main(String[] args) throws Exception {
        CertificateUpload.Result full = CertificateUpload.parse(
                EC_LEAF + "\n" + INTERMEDIATE + "\n" + ROOT, EC_PKCS8);
        check("EC, PKCS#8, full chain: accepted", full.problem == null);
        check("the root is left out", full.upload.chain.length == 2);
        check("the server's certificate first",
                CertificateUpload.names(full.upload.chain[0]).equals(
                        "panel.test, 192.0.2.51, 192.0.2.52"));
        check("the key belongs to it",
                CertificateUpload.belongsTo(full.upload.key, full.upload.chain[0]));

        CertificateUpload restored = CertificateUpload.restore(full.upload.chainText(),
                full.upload.keyText());
        check("kept and read back", restored != null && restored.chain.length == 2
                && restored.chain[0].equals(full.upload.chain[0])
                && restored.chain[1].equals(full.upload.chain[1]));
        CertificateUpload other = CertificateUpload.parse(RSA_LEAF, RSA_PKCS8).upload;
        check("read back with another key: refused",
                CertificateUpload.restore(full.upload.chainText(), other.keyText()) == null);
        check("nothing kept: nothing read back", CertificateUpload.restore("", "") == null
                && CertificateUpload.restore(null, full.upload.keyText()) == null);

        check("EC, SEC1 (acme.sh, openssl ec): accepted",
                CertificateUpload.parse(EC_LEAF, EC_SEC1).problem == null);
        check("RSA, PKCS#8: accepted", CertificateUpload.parse(RSA_LEAF, RSA_PKCS8).problem == null);
        CertificateUpload.Result asClient = CertificateUpload.parseClient(RSA_LEAF, RSA_PKCS8);
        check("a server certificate as MQTT's client certificate: refused, or taken when its"
                + " usage allows any", asClient.problem == null
                        || asClient.problem.contains("clientAuth"));
        check("RSA, PKCS#1 (BEGIN RSA PRIVATE KEY): accepted",
                CertificateUpload.parse(RSA_LEAF + "\n" + INTERMEDIATE, RSA_PKCS1).problem == null);
        check("the RSA name is its DNS name",
                CertificateUpload.names(other.chain[0]).equals("rsa.panel.test"));
        check("one file holding both: accepted",
                CertificateUpload.parse(EC_LEAF + "\n" + EC_PKCS8, "").problem == null);
        check("the two files swapped: accepted",
                CertificateUpload.parse(EC_PKCS8, EC_LEAF).problem == null);
        check("Windows line ends: accepted", CertificateUpload.parse(
                EC_LEAF.replace("\n", "\r\n"), EC_SEC1.replace("\n", "\r\n")).problem == null);

        expect("nothing chosen", CertificateUpload.parse("", ""), "no certificate was chosen");
        expect("nothing chosen, null", CertificateUpload.parse(null, null),
                "no certificate was chosen");
        expect("a key alone", CertificateUpload.parse("", EC_PKCS8),
                "no certificate was found; a certificate file begins with -----BEGIN CERTIFICATE-----");
        expect("a text that is no PEM", CertificateUpload.parse("hello", "world"),
                "no certificate was found; a certificate file begins with -----BEGIN CERTIFICATE-----");
        expect("a certificate request", CertificateUpload.parse(EC_REQUEST, EC_PKCS8),
                "that is a certificate request; upload the certificate the authority sent back for the request");
        expect("a certificate alone", CertificateUpload.parse(EC_LEAF, ""),
                "no private key was found; a key file begins with -----BEGIN PRIVATE KEY-----");
        expect("two keys", CertificateUpload.parse(EC_LEAF, EC_PKCS8 + "\n" + EC_SEC1),
                "more than one private key was given");
        String passphrase = "the private key is protected by a passphrase, and a panel has nowhere "
                + "to type one when the panel starts; save the key without one with openssl pkey -in key.pem "
                + "-out key-open.pem";
        expect("an encrypted PKCS#8 key", CertificateUpload.parse(EC_LEAF, EC_ENCRYPTED),
                passphrase);
        expect("an encrypted traditional key", CertificateUpload.parse(RSA_LEAF, RSA_ENCRYPTED),
                passphrase);
        expect("a key of another certificate", CertificateUpload.parse(EC_LEAF, OTHER_EC),
                "the private key does not belong to the certificate");
        expect("an RSA key for an EC certificate", CertificateUpload.parse(EC_LEAF, RSA_PKCS1),
                "the private key does not belong to the certificate");
        expect("an EC key for an RSA certificate", CertificateUpload.parse(RSA_LEAF, EC_PKCS8),
                "the private key does not belong to the certificate");
        expect("a SEC1 key with no EC certificate", CertificateUpload.parse(RSA_LEAF, EC_SEC1),
                "the private key does not belong to the certificate");
        expect("the intermediate first", CertificateUpload.parse(
                INTERMEDIATE + "\n" + EC_LEAF, EC_PKCS8),
                "the private key belongs to another certificate in the file; the server's own "
                        + "certificate has to come first");
        String[] distinct = {EC_LEAF, INTERMEDIATE, ROOT, RSA_LEAF, ED_LEAF, CLIENT_LEAF,
                KEY_AGREEMENT_LEAF, DIY_LEAF, SELF_SERVER_LEAF};
        check("nine to test with", distinct.length == CertificateUpload.MAX_CERTIFICATES + 1);
        String many = String.join("\n", distinct);
        expect("too many certificates", CertificateUpload.parse(many, EC_PKCS8),
                "more than " + CertificateUpload.MAX_CERTIFICATES + " certificates were given");
        expect("a broken certificate", CertificateUpload.parse(
                "-----BEGIN CERTIFICATE-----\nTUlJQ\n-----END CERTIFICATE-----", EC_PKCS8),
                "a certificate in the file cannot be read");
        expect("a broken key", CertificateUpload.parse(EC_LEAF,
                "-----BEGIN PRIVATE KEY-----\nTUlJQ\n-----END PRIVATE KEY-----"),
                "the private key cannot be read");
        CertificateUpload.Result edwards = CertificateUpload.parse(ED_LEAF, ED_KEY);
        check("an Ed25519 certificate: refused, its kind named", edwards.problem != null
                && edwards.problem.startsWith("the certificate's key is ")
                && edwards.problem.endsWith("; the web admin serves RSA and EC keys"));

        String both = EC_LEAF + "\n" + INTERMEDIATE + "\n" + EC_PKCS8;
        CertificateUpload.Result twice = CertificateUpload.parse(both, both);
        check("one file holding both, chosen twice: accepted", twice.problem == null
                && twice.upload.chain.length == 2);
        check("the full chain chosen twice: served once", CertificateUpload.parse(
                EC_LEAF + "\n" + INTERMEDIATE, EC_LEAF + "\n" + INTERMEDIATE + "\n" + EC_SEC1)
                .upload.chain.length == 2);
        expect("a client certificate", CertificateUpload.parse(CLIENT_LEAF, CLIENT_KEY),
                "the certificate is not one for a server (the extended key usage has no "
                        + "serverAuth), and no browser accepts such a certificate from a server");
        expect("a key usage without digitalSignature",
                CertificateUpload.parse(KEY_AGREEMENT_LEAF, KEY_AGREEMENT_KEY),
                "the certificate's key usage has no digitalSignature, and no browser accepts "
                        + "such a certificate from a server");
        CertificateUpload.Result diy = CertificateUpload.parse(DIY_LEAF, DIY_KEY);
        check("openssl req -x509 as it comes (CA:TRUE): accepted", diy.problem == null
                && diy.upload.chain[0].getBasicConstraints() >= 0);
        check("a self-signed server certificate (CA:FALSE): accepted",
                CertificateUpload.parse(SELF_SERVER_LEAF, SELF_SERVER_KEY).problem == null);
        // An authority's key usage allows signing certificates, not handshakes.
        expect("an authority with its key", CertificateUpload.parse(INTERMEDIATE, INTERMEDIATE_KEY),
                "the certificate's key usage has no digitalSignature, and no browser accepts "
                        + "such a certificate from a server");

        CertificateUpload.Result odd = CertificateUpload.parse(ODD_NAME_LEAF, ODD_NAME_KEY);
        check("a common name with markup reads as written",
                odd.problem == null && CertificateUpload.names(odd.upload.chain[0])
                        .equals("<img src=x onerror=alert(1)>\"'&amp;"));
        CertificateUpload.Result sixtyOne = CertificateUpload.parse(MANY_NAMES_LEAF, MANY_NAMES_KEY);
        check("sixty-one names: the first three and how many more",
                sixtyOne.problem == null && CertificateUpload.names(sixtyOne.upload.chain[0]).equals(
                        "host00.very-long-subdomain-name.example.home.lan, "
                                + "host01.very-long-subdomain-name.example.home.lan, "
                                + "host02.very-long-subdomain-name.example.home.lan, and 58 more"));
        check("RFC 2253: an escaped comma", "Panel, Hall".equals(
                CertificateUpload.commonName("CN=Panel\\, Hall,O=Home")));
        check("RFC 2253: hex escapes, UTF-8 included", "<è>".equals(
                CertificateUpload.commonName("CN=\\3C\\C3\\A8\\3E")));
        check("RFC 2253: the common name after another part, a plus kept",
                "a+b".equals(CertificateUpload.commonName("O=Home,CN=a\\+b")));
        check("RFC 2253: no common name, the whole name",
                "O=Home".equals(CertificateUpload.commonName("O=Home")));
        check("control characters out", "abc".equals(CertificateUpload.cleanName("a\nb\tc")));
        expect("a name longer than any DNS name", CertificateUpload.parse(LONG_NAME_LEAF,
                LONG_NAME_KEY), "a name in the certificate is longer than 253 characters, which "
                        + "no browser matches to an address");

        long day = 24L * 60 * 60 * 1000;
        long notAfter = full.upload.chain[0].getNotAfter().getTime();
        check("valid: until the day, held together", CertificateUpload.validity(notAfter,
                notAfter - day).matches("until\u00a0\\d{1,2}\u00a0[A-Z][a-z]{2}\u00a0\\d{4}"));
        check("past it: expired on the day", CertificateUpload.validity(notAfter, notAfter + day)
                .startsWith("expired on\u00a0") && CertificateUpload.expired(notAfter, notAfter + 1)
                && !CertificateUpload.expired(notAfter, notAfter));
        System.out.println("CertificateUpload host tests passed");
    }

    private static void expect(String name, CertificateUpload.Result result, String problem) {
        if (result.upload != null || !problem.equals(result.problem)) {
            throw new AssertionError(name + ": expected \"" + problem + "\", got \""
                    + result.problem + "\"");
        }
    }

    private static void check(String name, boolean condition) {
        if (!condition) {
            throw new AssertionError(name);
        }
    }

    private static final String ROOT;
    private static final String INTERMEDIATE;
    private static final String INTERMEDIATE_KEY;
    private static final String EC_LEAF;
    private static final String EC_PKCS8;
    private static final String EC_SEC1;
    private static final String EC_ENCRYPTED;
    private static final String EC_REQUEST;
    private static final String RSA_LEAF;
    private static final String RSA_PKCS8;
    private static final String RSA_PKCS1;
    private static final String RSA_ENCRYPTED;
    private static final String OTHER_EC;
    private static final String ED_LEAF;
    private static final String ED_KEY;
    private static final String CLIENT_LEAF;
    private static final String CLIENT_KEY;
    private static final String KEY_AGREEMENT_LEAF;
    private static final String KEY_AGREEMENT_KEY;
    private static final String DIY_LEAF;
    private static final String DIY_KEY;
    private static final String SELF_SERVER_LEAF;
    private static final String SELF_SERVER_KEY;
    private static final String ODD_NAME_LEAF;
    private static final String ODD_NAME_KEY;
    private static final String MANY_NAMES_LEAF;
    private static final String MANY_NAMES_KEY;
    private static final String LONG_NAME_LEAF;
    private static final String LONG_NAME_KEY;

    static {
        Path folder = null;
        try {
            folder = Files.createTempDirectory("muralis-certificates");

            ecKey(folder, "root.key");
            certificate(folder, "root", "Muralis Test Root", null,
                    "basicConstraints = critical, CA:TRUE",
                    "keyUsage = critical, keyCertSign, cRLSign");
            ecKey(folder, "intermediate.key");
            certificate(folder, "intermediate", "Muralis Test Intermediate", "root",
                    "basicConstraints = critical, CA:TRUE, pathlen:0",
                    "keyUsage = critical, keyCertSign, cRLSign");
            ROOT = read(folder, "root.pem", "CERTIFICATE");
            INTERMEDIATE = read(folder, "intermediate.pem", "CERTIFICATE");
            INTERMEDIATE_KEY = read(folder, "intermediate.key", "PRIVATE KEY");

            ecKey(folder, "ec.key");
            certificate(folder, "ec", "panel.test", "intermediate",
                    "subjectAltName = DNS:panel.test, IP:192.0.2.51, IP:192.0.2.52",
                    "extendedKeyUsage = serverAuth",
                    "keyUsage = critical, digitalSignature");
            openssl(folder, "pkey", "-in", "ec.key", "-traditional", "-out", "ec-sec1.key");
            openssl(folder, "pkey", "-in", "ec.key", "-aes256", "-passout", "pass:secret",
                    "-out", "ec-encrypted.key");
            openssl(folder, "req", "-new", "-key", "ec.key", "-subj", "/CN=panel.test",
                    "-out", "ec.csr");
            EC_LEAF = read(folder, "ec.pem", "CERTIFICATE");
            EC_PKCS8 = read(folder, "ec.key", "PRIVATE KEY");
            EC_SEC1 = read(folder, "ec-sec1.key", "EC PRIVATE KEY");
            EC_ENCRYPTED = read(folder, "ec-encrypted.key", "ENCRYPTED PRIVATE KEY");
            EC_REQUEST = read(folder, "ec.csr", "CERTIFICATE REQUEST");

            openssl(folder, "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048",
                    "-out", "rsa.key");
            certificate(folder, "rsa", "rsa.panel.test", "intermediate",
                    "subjectAltName = DNS:rsa.panel.test",
                    "extendedKeyUsage = serverAuth");
            openssl(folder, "pkey", "-in", "rsa.key", "-traditional", "-out", "rsa-pkcs1.key");
            openssl(folder, "pkey", "-in", "rsa.key", "-traditional", "-aes128",
                    "-passout", "pass:secret", "-out", "rsa-encrypted.key");
            RSA_LEAF = read(folder, "rsa.pem", "CERTIFICATE");
            RSA_PKCS8 = read(folder, "rsa.key", "PRIVATE KEY");
            RSA_PKCS1 = read(folder, "rsa-pkcs1.key", "RSA PRIVATE KEY");
            RSA_ENCRYPTED = read(folder, "rsa-encrypted.key", "RSA PRIVATE KEY");

            ecKey(folder, "other.key");
            OTHER_EC = read(folder, "other.key", "PRIVATE KEY");

            openssl(folder, "genpkey", "-algorithm", "ED25519", "-out", "ed.key");
            certificate(folder, "ed", "ed.panel.test", null,
                    "basicConstraints = critical, CA:TRUE");
            ED_LEAF = read(folder, "ed.pem", "CERTIFICATE");
            ED_KEY = read(folder, "ed.key", "PRIVATE KEY");

            ecKey(folder, "client.key");
            certificate(folder, "client", "client.panel.test", "intermediate",
                    "extendedKeyUsage = clientAuth",
                    "keyUsage = critical, digitalSignature");
            CLIENT_LEAF = read(folder, "client.pem", "CERTIFICATE");
            CLIENT_KEY = read(folder, "client.key", "PRIVATE KEY");

            ecKey(folder, "agreement.key");
            certificate(folder, "agreement", "ku.panel.test", "intermediate",
                    "keyUsage = critical, keyAgreement",
                    "subjectAltName = DNS:ku.panel.test");
            KEY_AGREEMENT_LEAF = read(folder, "agreement.pem", "CERTIFICATE");
            KEY_AGREEMENT_KEY = read(folder, "agreement.key", "PRIVATE KEY");

            // openssl's own configuration on purpose: what a person gets who types this.
            openssl(folder, "req", "-x509", "-newkey", "ec", "-pkeyopt",
                    "ec_paramgen_curve:P-256", "-nodes", "-keyout", "diy.key",
                    "-subj", "/CN=diy.panel.test", "-days", "3650", "-out", "diy.pem");
            DIY_LEAF = read(folder, "diy.pem", "CERTIFICATE");
            DIY_KEY = read(folder, "diy.key", "PRIVATE KEY");

            ecKey(folder, "self.key");
            certificate(folder, "self", "self.panel.test", null,
                    "basicConstraints = critical, CA:FALSE",
                    "subjectAltName = DNS:self.panel.test");
            SELF_SERVER_LEAF = read(folder, "self.pem", "CERTIFICATE");
            SELF_SERVER_KEY = read(folder, "self.key", "PRIVATE KEY");

            ecKey(folder, "odd.key");
            certificate(folder, "odd", "<img src=x onerror=alert(1)>\"'&amp;", "intermediate",
                    "keyUsage = critical, digitalSignature");
            ODD_NAME_LEAF = read(folder, "odd.pem", "CERTIFICATE");
            ODD_NAME_KEY = read(folder, "odd.key", "PRIVATE KEY");

            StringBuilder names = new StringBuilder("subjectAltName = ");
            for (int host = 0; host < 60; host++) {
                names.append(String.format(Locale.ROOT,
                        "DNS:host%02d.very-long-subdomain-name.example.home.lan, ", host));
            }
            ecKey(folder, "many.key");
            certificate(folder, "many", "many", "intermediate", names + "IP:192.0.2.51");
            MANY_NAMES_LEAF = read(folder, "many.pem", "CERTIFICATE");
            MANY_NAMES_KEY = read(folder, "many.key", "PRIVATE KEY");

            ecKey(folder, "long.key");
            certificate(folder, "long", "long", "intermediate",
                    "subjectAltName = DNS:" + ("a".repeat(60) + ".").repeat(5) + "lan");
            LONG_NAME_LEAF = read(folder, "long.pem", "CERTIFICATE");
            LONG_NAME_KEY = read(folder, "long.key", "PRIVATE KEY");
        } catch (IOException problem) {
            throw new AssertionError("the test certificates could not be made: " + problem, problem);
        } finally {
            delete(folder);
        }
    }

    private static void ecKey(Path folder, String file) throws IOException {
        openssl(folder, "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:P-256",
                "-out", file);
    }

    private static void certificate(Path folder, String name, String commonName, String issuer,
            String... extensions) throws IOException {
        Files.writeString(folder.resolve(name + ".cnf"),
                "[req]\ndistinguished_name = subject\nx509_extensions = extensions\n"
                        + "[subject]\n[extensions]\n" + String.join("\n", extensions) + "\n");
        List<String> arguments = new ArrayList<>(List.of("req", "-x509", "-config", name + ".cnf",
                "-key", name + ".key", "-subj", "/CN=" + commonName, "-days", "3650",
                "-out", name + ".pem"));
        if (issuer != null) {
            arguments.addAll(List.of("-CA", issuer + ".pem", "-CAkey", issuer + ".key"));
        }
        openssl(folder, arguments.toArray(new String[0]));
    }

    private static void openssl(Path folder, String... arguments) throws IOException {
        List<String> command = new ArrayList<>(List.of("openssl"));
        command.addAll(List.of(arguments));
        Process process;
        try {
            process = new ProcessBuilder(command).directory(folder.toFile())
                    .redirectErrorStream(true).start();
        } catch (IOException missing) {
            throw new AssertionError("openssl cannot be run, and this test makes its certificates "
                    + "with it; install openssl 3.0 or newer (" + missing.getMessage() + ")");
        }
        process.getOutputStream().close();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            if (process.waitFor() != 0) {
                throw new AssertionError(String.join(" ", command) + " failed:\n" + output);
            }
        } catch (InterruptedException interrupted) {
            throw new AssertionError("interrupted while openssl ran", interrupted);
        }
    }

    private static String read(Path folder, String file, String label) throws IOException {
        String text = Files.readString(folder.resolve(file));
        check(file + " is a " + label, text.startsWith("-----BEGIN " + label + "-----"));
        return text;
    }

    private static void delete(Path folder) {
        if (folder == null) {
            return;
        }
        File[] files = folder.toFile().listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        check("the folder with the test keys is removed", folder.toFile().delete());
    }
}
