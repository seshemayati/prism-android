package com.sepehr.prism.service;

import android.content.Context;
import com.sepehr.prism.core.HuggingFace;
import com.sepehr.prism.core.ProxySpec;
import com.sepehr.prism.data.SecretBox;
import com.sepehr.prism.data.Settings;
import com.sepehr.prism.engine.DownloadEngine;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Hugging Face API calls (upstream hf_search/hf_repo): search, repository
 * info with file sizes/SHA-256, and the recursive tree listing when
 * siblings carry no sizes. Goes through the global proxy like a download;
 * the access token is sent only to the configured server, only for the
 * repository call (upstream sends it there, not for search).
 */
public final class HfApi {
    private HfApi() {}

    private static final int MAX_API_BODY = 32 << 20;
    private static final int TIMEOUT_MS = 30_000;

    public static final class HfException extends Exception {
        public final HuggingFace.Problem problem;
        HfException(HuggingFace.Problem problem) {
            super(problem.code);
            this.problem = problem;
        }
    }

    public static List<HuggingFace.Hit> search(Context ctx, String query,
                                               String sort) throws HfException {
        Settings settings = new Settings(ctx);
        String url = HuggingFace.searchUrl(settings.hfEndpoint(), query, sort);
        String body = get(ctx, url, false);
        try {
            return HuggingFace.parseSearch(body);
        } catch (Exception e) {
            throw new HfException(HuggingFace.Problem.SERVER);
        }
    }

    public static HuggingFace.Repo repo(Context ctx, String input)
            throws HfException {
        Settings settings = new Settings(ctx);
        HuggingFace.Link link = HuggingFace.parse(input, settings.hfEndpoint());
        if (link == null || !link.isRepo())
            throw new HfException(HuggingFace.Problem.NOT_FOUND);
        String body = get(ctx,
                HuggingFace.repoApiUrl(settings.hfEndpoint(), link.repo), true);
        HuggingFace.Repo repo;
        try {
            repo = HuggingFace.parseRepo(body, link.repo, settings.hfEndpoint());
        } catch (Exception e) {
            throw new HfException(HuggingFace.Problem.SERVER);
        }
        // Siblings without sizes (some mirrors/datasets): fill from the
        // recursive tree listing, which also carries the LFS oid.
        if (HuggingFace.needsTree(repo)) {
            try {
                String tree = get(ctx, HuggingFace.treeApiUrl(
                        settings.hfEndpoint(), link.repo), true);
                HuggingFace.mergeTree(repo, HuggingFace.parseTree(tree));
            } catch (HfException e) {
                if (repo.files.isEmpty()) throw e;
                // Keep the siblings answer; sizes show as unknown.
            } catch (Exception ignored) {}
        }
        return repo;
    }

    private static String get(Context ctx, String url, boolean withToken)
            throws HfException {
        Settings settings = new Settings(ctx);
        Manager manager = Manager.get(ctx);
        ProxySpec proxy = manager.proxyForUrl(url);
        DownloadEngine.HttpTransport transport =
                new DownloadEngine.HttpTransport(proxy);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", "Prism/1.1.2 (Android)");
        headers.put("Accept", "application/json");
        headers.put("Accept-Encoding", "identity");
        String token = withToken ? HuggingFace.cleanToken(
                SecretBox.decrypt(settings.hfTokenEnc())) : null;
        if (token != null) headers.put("Authorization", "Bearer " + token);
        DownloadEngine.Response r;
        try {
            r = transport.open(url, headers);
        } catch (IOException e) {
            throw new HfException(HuggingFace.Problem.NETWORK);
        }
        try {
            if (r.code < 200 || r.code >= 300) {
                throw new HfException(HuggingFace.Problem.fromStatus(
                        r.code, r.header("x-error-code"), token != null));
            }
            byte[] bytes = readCapped(r.body, MAX_API_BODY);
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new HfException(HuggingFace.Problem.NETWORK);
        } finally {
            r.close();
        }
    }

    static byte[] readCapped(InputStream in, int cap) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (n == 0) continue;
            if (out.size() + n > cap)
                throw new IOException("response too large");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /** Whether a token is stored (for the gated-model hint). */
    public static boolean hasToken(Context ctx) {
        return HuggingFace.cleanToken(SecretBox.decrypt(
                new Settings(ctx).hfTokenEnc())) != null;
    }

    public static void saveToken(Context ctx, String token) {
        String clean = HuggingFace.cleanToken(token);
        new Settings(ctx).put("huggingFace.tokenEnc",
                clean == null ? "" : SecretBox.encrypt(clean));
    }
}
