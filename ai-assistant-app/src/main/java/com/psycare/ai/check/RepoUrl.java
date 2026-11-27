package com.psycare.ai.check;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Set;

/**
 * 仓库地址解析与校验。
 *
 * <p><b>这里是唯一的 SSRF 防线。</b>用户能控制的只有这个字符串，如果放行任意 host，
 * 服务器就会替他去访问 {@code http://127.0.0.1:6379} 或云厂商元数据地址
 * {@code http://169.254.169.254/}。所以采用<b>host 白名单</b>而不是黑名单：
 * 只有列在 {@link #ALLOWED_HOSTS} 里的域名才允许克隆，其余一律拒绝。
 *
 * <p>白名单比「禁止内网 IP」更可靠 —— 后者要处理 IPv6、十进制 IP、DNS 重绑定等
 * 一堆绕过手法，而白名单从根上就没有这些口子。
 */
public final class RepoUrl {

    /** 允许克隆的域名。加 Gitee 只需在这里补一条。 */
    private static final Set<String> ALLOWED_HOSTS = Set.of(
            "github.com",
            "www.github.com"
    );

    private final String host;
    private final String owner;
    private final String repo;

    private RepoUrl(String host, String owner, String repo) {
        this.host = host;
        this.owner = owner;
        this.repo = repo;
    }

    /**
     * 解析用户输入。
     *
     * @throws IllegalArgumentException 地址不合法时抛出，消息直接面向用户展示
     */
    public static RepoUrl parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("请先填写仓库地址");
        }
        String text = raw.trim();

        // 允许用户省略协议头：github.com/owner/repo
        if (!text.contains("://")) {
            text = "https://" + text;
        }

        URI uri;
        try {
            uri = new URI(text);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("地址格式不正确，无法解析");
        }

        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException("只支持 http / https 地址");
        }

        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!ALLOWED_HOSTS.contains(host)) {
            throw new IllegalArgumentException("暂只支持 github.com 的公开仓库");
        }

        String path = uri.getPath() == null ? "" : uri.getPath();
        String[] parts = path.split("/");
        // 前两段必须是 owner / repo；后面允许带 /tree/main/sub 这类多余路径，直接忽略
        String owner = parts.length > 1 ? parts[1] : "";
        String repo = parts.length > 2 ? parts[2] : "";

        if (owner.isBlank() || repo.isBlank()) {
            throw new IllegalArgumentException("地址需精确到仓库，例如 https://github.com/owner/repo");
        }
        if (repo.endsWith(".git")) {
            repo = repo.substring(0, repo.length() - 4);
        }
        // 仓库名里出现这些字符说明地址被拼坏了（正常仓库名只含字母数字 . - _）
        if (!repo.matches("[A-Za-z0-9._-]+") || !owner.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("仓库地址含有非法字符，请检查是否复制完整");
        }

        return new RepoUrl(host, owner, repo);
    }

    /** 给 git clone 用的地址（统一 https + .git 后缀）。 */
    public String cloneUrl() {
        return "https://" + host + "/" + owner + "/" + repo + ".git";
    }

    /** 规范化后的展示地址，报告里存这个，避免同一仓库因写法不同产生多条记录。 */
    public String canonical() {
        return "https://" + host + "/" + owner + "/" + repo;
    }

    public String getHost() {
        return host;
    }

    public String getOwner() {
        return owner;
    }

    public String getRepo() {
        return repo;
    }

    /** owner/repo，用作临时目录名和日志标识。 */
    public String slug() {
        return owner + "__" + repo;
    }
}
