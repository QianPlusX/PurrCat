const REPO_RE = /^[a-zA-Z0-9._-]+\/[a-zA-Z0-9._-]+$/;

async function fetchRepoPulse(ctx, repo) {
  const clean = String(repo || "").trim();
  if (!REPO_RE.test(clean)) throw new Error("仓库格式需为 owner/repo");
  const headers = {
    accept: "application/vnd.github+json",
    "user-agent": "PurrCat-GitHub-Pulse/1.0",
  };
  if (ctx.secrets) {
    const token = await ctx.secrets.get("github_token").catch(() => null);
    if (token) headers.authorization = `Bearer ${token}`;
  }
  if (!ctx.net) {
    const cached = await ctx.storage.get(`pulse:${clean}`);
    if (cached && typeof cached === "object") return {...cached, cached: true};
    return {
      repo: clean,
      stars: 0,
      forks: 0,
      openIssues: 0,
      language: "未授权网络",
      updatedAt: "",
      offline: true,
    };
  }
  const res = await ctx.net.fetch(`https://api.github.com/repos/${clean}`, {
    method: "GET",
    headers,
    timeoutMs: 10_000,
  });
  if (!res.ok) throw new Error(`GitHub API HTTP ${res.status}`);
  const data = JSON.parse(res.body || "{}");
  const summary = {
    repo: data.full_name || clean,
    stars: Number(data.stargazers_count || 0),
    forks: Number(data.forks_count || 0),
    openIssues: Number(data.open_issues_count || 0),
    language: String(data.language || "Unknown"),
    updatedAt: String(data.pushed_at || data.updated_at || ""),
    fetchedAt: Date.now(),
  };
  await ctx.storage.set(`pulse:${clean}`, summary);
  return summary;
}

function buildDashboardTree(summary) {
  return {
    title: `GitHub Pulse · ${summary.repo}`,
    subtitle: summary.offline ? "未授权 net.http（离线占位）" : (summary.updatedAt ? `最近推送 ${summary.updatedAt}` : "实时状态"),
    refreshIntervalMs: 60_000,
    nodes: [
      {
        type: "row",
        children: [
          {type: "metric", label: "Stars", value: String(summary.stars), tone: "accent"},
          {type: "metric", label: "Forks", value: String(summary.forks)},
          {type: "metric", label: "Issues", value: String(summary.openIssues), tone: summary.openIssues > 20 ? "warning" : "success"},
        ],
      },
      {
        type: "kv",
        items: [
          {key: "仓库", value: summary.repo},
          {key: "主语言", value: summary.language || "Unknown"},
        ],
      },
      {
        type: "row",
        children: [
          {
            type: "button",
            label: "刷新数据",
            tone: "accent",
            action: {type: "rpc", method: "refresh", params: {repo: summary.repo}},
          },
          {
            type: "button",
            label: "打开面板",
            action: {type: "surface", surfaceId: "dashboard"},
          },
        ],
      },
    ],
  };
}

export async function activate(ctx) {
  const defaultRepo = () => String(ctx.settings.get()?.repo || "octocat/Hello-World").trim();

  ctx.rpc.register("refresh", async params => {
    const repo = String(params?.repo || defaultRepo()).trim();
    const summary = await fetchRepoPulse(ctx, repo);
    await ctx.ui.invalidateSurface("dashboard");
    await ctx.ui.invalidateSurface("home-card");
    return summary;
  });

  ctx.rpc.register("setToken", async params => {
    if (!ctx.secrets) throw new Error("未授予 secrets.local 权限");
    const token = String(params?.token || "").trim();
    if (!token) {
      await ctx.secrets.delete("github_token");
      return {ok: true, configured: false};
    }
    await ctx.secrets.set("github_token", token);
    return {ok: true, configured: true};
  });

  ctx.commands.register("gh-pulse", {
    description: "查询 GitHub 仓库实时状态（/gh-pulse owner/repo）",
    async handler({args}) {
      const repo = String(args || "").trim() || defaultRepo();
      const summary = await fetchRepoPulse(ctx, repo);
      await ctx.ui.invalidateSurface("dashboard");
      return {
        ok: true,
        message: `${summary.repo}: ★ ${summary.stars} · Forks ${summary.forks} · Open Issues ${summary.openIssues}`,
        summary,
      };
    },
  });

  ctx.ui.registerSurface({
    id: "dashboard",
    title: "GitHub 仓库动态",
    description: "查看仓库指标与 Token 配置",
    async render({params}) {
      const repo = String(params?.repo || defaultRepo()).trim();
      const cached = await ctx.storage.get(`pulse:${repo}`);
      const summary = cached && typeof cached === "object"
        ? cached
        : await fetchRepoPulse(ctx, repo).catch(err => ({
            repo, stars: 0, forks: 0, openIssues: 0, language: err?.message || "加载失败", offline: true,
          }));
      return buildDashboardTree(summary);
    },
  });

  ctx.ui.registerSlot({
    id: "home-card",
    slot: "home.banner",
    label: "GitHub Pulse",
    description: "仓库实时指标卡",
    priority: 40,
    surfaceId: "dashboard",
    async render() {
      const repo = defaultRepo();
      const cached = await ctx.storage.get(`pulse:${repo}`);
      if (!cached || typeof cached !== "object") return {hidden: true, nodes: []};
      return buildDashboardTree(cached);
    },
  });
}
