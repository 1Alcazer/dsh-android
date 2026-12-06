import { chmodSync, existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from "node:fs";
import https from "node:https";
import { basename, join } from "node:path";
import z from "@deepseek-ai/schemastery";
import { ToolArgsError, defineTool } from "@deepseek-ai/dsh-tools";
import {
	ensureSandboxDir,
	resolvePathIn,
	resolveWorkspaceCwd,
	runBinary,
	suiteOutputSpec,
	suiteResult,
	trimText
} from "@deepseek-ai/dsh-android-suites-common";

export const name = "plugin-github";
export const inject = ["tools"];
export const Config = z.object({
	apiBaseUrl: z.string().default("https://api.github.com"),
	timeoutMs: z.number().default(120000)
}).default({});

function tokenStorePath() {
	const dir = ensureSandboxDir("github", "auth");
	return join(dir, "github.token");
}

function getToken(explicitToken) {
	if (explicitToken && explicitToken.trim()) return explicitToken.trim();
	const envTok = process.env.GITHUB_TOKEN || process.env.GH_TOKEN;
	if (envTok && envTok.trim()) return envTok.trim();
	const p = tokenStorePath();
	if (existsSync(p)) {
		const saved = readFileSync(p, "utf8").trim();
		if (saved) return saved;
	}
	return "";
}

function saveToken(token) {
	const p = tokenStorePath();
	writeFileSync(p, `${token.trim()}\n`, { mode: 0o600 });
	process.env.GITHUB_TOKEN = token.trim();
	process.env.GH_TOKEN = token.trim();
	return p;
}

function githubApiRequest(method, apiPath, opts = {}) {
	const token = getToken(opts.token);
	const headers = {
		Accept: opts.accept || "application/vnd.github+json",
		"User-Agent": "dsh-android/0.2.3-alpha.3",
		"X-GitHub-Api-Version": "2022-11-28",
		...(opts.headers || {})
	};
	if (token) headers.Authorization = `Bearer ${token}`;

	let bodyBuffer;
	if (opts.rawBody !== undefined) {
		bodyBuffer = opts.rawBody;
		if (opts.contentType) headers["Content-Type"] = opts.contentType;
		headers["Content-Length"] = String(bodyBuffer.length);
	} else if (opts.body !== undefined) {
		bodyBuffer = Buffer.from(JSON.stringify(opts.body), "utf8");
		headers["Content-Type"] = "application/json";
		headers["Content-Length"] = String(bodyBuffer.length);
	}

	const urlStr = apiPath.startsWith("http")
		? apiPath
		: `${(opts.apiBaseUrl || "https://api.github.com").replace(/\/$/, "")}${apiPath.startsWith("/") ? "" : "/"}${apiPath}`;
	const url = new URL(urlStr);

	return new Promise((resolvePromise) => {
		const req = https.request(
			url,
			{
				method: method || "GET",
				headers,
				timeout: opts.timeoutMs || 60000
			},
			(res) => {
				const chunks = [];
				res.on("data", (c) => chunks.push(c));
				res.on("end", () => {
					const raw = Buffer.concat(chunks);
					const text = raw.toString("utf8");
					let json;
					try {
						json = text ? JSON.parse(text) : null;
					} catch {
						json = undefined;
					}
					const status = res.statusCode || 0;
					resolvePromise({
						ok: status >= 200 && status < 300,
						status,
						data: json !== undefined ? json : text,
						raw
					});
				});
			}
		);
		req.on("error", (err) => {
			resolvePromise({ ok: false, status: 0, error: err.message });
		});
		req.on("timeout", () => {
			req.destroy(new Error("GitHub API request timed out"));
		});
		if (bodyBuffer) req.write(bodyBuffer);
		req.end();
	});
}

function withTokenRemoteUrl(url, token) {
	if (!token || !/^https:\/\/github\.com\//i.test(url)) return url;
	return url.replace(/^https:\/\//i, `https://x-access-token:${encodeURIComponent(token)}@`);
}

function redactSecrets(text, token) {
	if (!text) return "";
	return token ? String(text).split(token).join("[REDACTED]") : String(text);
}

function encodeRepoPath(repoPath) {
	return String(repoPath)
		.split("/")
		.filter(Boolean)
		.map(encodeURIComponent)
		.join("/");
}

export async function apply(ctx, config) {
	const outputSpec = suiteOutputSpec();

	ctx.tools.register(
		defineTool({
			name: "github_auth",
			description: "Configure and verify native Git + GitHub authentication (PAT token, gh CLI session, Ed25519 SSH keys, git identity).",
			parameters: {
				action: {
					type: "string",
					required: true,
					enum: ["status", "login_token", "ssh_keygen", "git_identity"],
					description: "Auth action to execute."
				},
				token: { type: "string", description: "GitHub Personal Access Token for login_token." },
				name: { type: "string", description: "Git author name for git_identity." },
				email: { type: "string", description: "Git author email for git_identity / ssh_keygen." },
				passphrase: { type: "string", description: "Optional SSH key passphrase (empty by default)." }
			},
			output: outputSpec,
			async execute(args, exec) {
				if (args.action === "status") {
					const tok = getToken();
					const userRes = tok ? await githubApiRequest("GET", "/user", { token: tok, apiBaseUrl: config.apiBaseUrl }) : null;
					const ghStatus = await runBinary("gh", ["auth", "status"], { signal: exec.signal });
					const sshDir = join(process.env.HOME || "/tmp", ".ssh");
					const pubPath = join(sshDir, "id_ed25519.pub");
					return suiteResult(
						true,
						tok
							? `GitHub authenticated${userRes?.data?.login ? ` as @${userRes.data.login}` : ""}`
							: "No GitHub token stored yet; call github_auth(action='login_token', token='...')",
						{
							hasToken: Boolean(tok),
							user: userRes?.data?.login ? { login: userRes.data.login, name: userRes.data.name, id: userRes.data.id } : null,
							ghStatus: ghStatus.stdout || ghStatus.stderr,
							sshPublicKey: existsSync(pubPath) ? readFileSync(pubPath, "utf8").trim() : null
						}
					);
				}

				if (args.action === "login_token") {
					if (!args.token?.trim()) throw new ToolArgsError(["token is required for login_token"]);
					const tok = args.token.trim();
					const verify = await githubApiRequest("GET", "/user", { token: tok, apiBaseUrl: config.apiBaseUrl });
					if (!verify.ok) {
						return suiteResult(false, `GitHub rejected token (HTTP ${verify.status})`, verify.data);
					}
					const storedAt = saveToken(tok);
					// Persist gh hosts.yml cleanly without interactive prompts
					const ghDir = process.env.GH_CONFIG_DIR || ensureSandboxDir("github", "gh-config");
					mkdirSync(ghDir, { recursive: true });
					const hostsYaml = `github.com:\n    oauth_token: ${tok}\n    user: ${verify.data.login}\n    git_protocol: https\n`;
					writeFileSync(join(ghDir, "hosts.yml"), hostsYaml, { mode: 0o600 });
					await runBinary("git", ["config", "--global", "credential.helper", "cache --timeout=86400"], { signal: exec.signal });
					return suiteResult(true, `Authenticated GitHub & gh CLI natively as @${verify.data.login}`, {
						login: verify.data.login,
						name: verify.data.name,
						tokenFile: storedAt
					});
				}

				if (args.action === "ssh_keygen") {
					const sshDir = join(process.env.HOME || "/tmp", ".ssh");
					mkdirSync(sshDir, { recursive: true, mode: 0o700 });
					const keyPath = join(sshDir, "id_ed25519");
					const pubPath = `${keyPath}.pub`;
					if (!existsSync(keyPath)) {
						const res = await runBinary(
							"ssh-keygen",
							["-t", "ed25519", "-C", args.email || "dsh@android", "-N", args.passphrase || "", "-f", keyPath],
							{ signal: exec.signal }
						);
						if (!res.ok) return suiteResult(false, "ssh-keygen failed", res);
					}
					chmodSync(keyPath, 0o600);
					const pubKey = readFileSync(pubPath, "utf8").trim();
					return suiteResult(true, `Ed25519 SSH key ready at ${keyPath}`, { keyPath, publicKey: pubKey });
				}

				if (args.action === "git_identity") {
					if (!args.name && !args.email) throw new ToolArgsError(["Provide name and/or email"]);
					if (args.name) await runBinary("git", ["config", "--global", "user.name", args.name], { signal: exec.signal });
					if (args.email) await runBinary("git", ["config", "--global", "user.email", args.email], { signal: exec.signal });
					await runBinary("git", ["config", "--global", "init.defaultBranch", "main"], { signal: exec.signal });
					return suiteResult(true, "Updated global Git identity", { name: args.name, email: args.email });
				}
			},
			presentCall: (args) => ({ card: "generic", title: `GitHub Auth (${args.action})`, kind: "other" })
		})
	);

	ctx.tools.register(
		defineTool({
			name: "github_git",
			description: "Run any native Git operation (clone, status, diff, log, branch, checkout, add, commit, push, pull, fetch, merge, rebase, tag, remote) directly on Bionic ARM64 with automatic safe.directory and stored GitHub credentials.",
			parameters: {
				command: { type: "string", required: true, description: "Git subcommand: clone, init, status, diff, log, branch, checkout, add, commit, push, pull, fetch, merge, rebase, stash, tag, remote, etc." },
				args: { type: "array", items: { type: "string" }, description: "Extra arguments passed to git." },
				cwd: { type: "string", description: "Target repository working directory (defaults to active workspace)." },
				token: { type: "string", description: "Optional override PAT for authenticated HTTPS clone/push/pull." }
			},
			output: outputSpec,
			async execute(args, exec) {
				const cwd = await resolveWorkspaceCwd(ctx, exec, args.cwd);
				mkdirSync(cwd, { recursive: true });
				await runBinary("git", ["config", "--global", "--add", "safe.directory", cwd], { signal: exec.signal });
				const tok = getToken(args.token);
				const subArgs = [args.command, ...(args.args || []).map((a) => (/^https:\/\/github\.com\//i.test(a) ? withTokenRemoteUrl(a, tok) : a))];
				// Ensure origin push/pull works seamlessly when HTTPS remote lacks token
				const gitEnv = { GIT_CONFIG_NOSYSTEM: "1", GIT_TERMINAL_PROMPT: "0" };
				if (tok && ["push", "pull", "fetch", "ls-remote"].includes(args.command)) {
					const remoteUrl = await runBinary("git", ["remote", "get-url", "origin"], { cwd, signal: exec.signal });
					if (remoteUrl.ok && /^https:\/\/github\.com\//i.test(remoteUrl.stdout) && !subArgs.some((x) => x.includes("github.com"))) {
						// Inject transient auth header via -c http.extraheader
						const basic = Buffer.from(`x-access-token:${tok}`, "utf8").toString("base64");
						subArgs.unshift("-c", `http.https://github.com/.extraheader=Authorization: Basic ${basic}`);
					}
				}
				const res = await runBinary("git", subArgs, { cwd, env: gitEnv, timeoutMs: config.timeoutMs, signal: exec.signal });
				const stdout = redactSecrets(res.stdout, tok);
				const stderr = redactSecrets(res.stderr, tok);
				return suiteResult(
					res.ok,
					`git ${args.command} ${res.ok ? "succeeded" : `failed (exit ${res.exitCode})`}`,
					{ cwd, exitCode: res.exitCode, stdout: trimText(stdout), stderr: trimText(stderr) }
				);
			},
			presentCall: (args) => ({ card: "generic", title: `git ${args.command}`, kind: "execute", rawInput: args })
		})
	);

	ctx.tools.register(
		defineTool({
			name: "github_repo",
			description: "Direct native GitHub REST API repository control: list, get, create, fork, edit, delete, branches, read/write/commit files directly via GitHub Contents API, and search repositories.",
			parameters: {
				action: {
					type: "string",
					required: true,
					enum: ["list", "get", "create", "fork", "edit", "delete", "branches", "read_file", "write_file", "search", "api"]
				},
				owner: { type: "string", description: "Repository owner or org." },
				repo: { type: "string", description: "Repository name." },
				path: { type: "string", description: "File path inside repo (for read_file/write_file/api)." },
				branch: { type: "string", description: "Branch or ref." },
				content: { type: "string", description: "File text content for write_file." },
				message: { type: "string", description: "Commit message for write_file." },
				query: { type: "string", description: "Search query for search." },
				method: { type: "string", description: "HTTP method for custom api calls." },
				payload: { type: "json", description: "Optional JSON payload body for create/edit/api." },
				token: { type: "string" }
			},
			output: outputSpec,
			async execute(args, exec) {
				const tok = getToken(args.token);
				const base = config.apiBaseUrl;
				let res;
				switch (args.action) {
					case "list":
						res = await githubApiRequest("GET", args.owner ? `/users/${args.owner}/repos?per_page=50&sort=updated` : "/user/repos?per_page=50&sort=updated", { token: tok, apiBaseUrl: base });
						break;
					case "get":
						res = await githubApiRequest("GET", `/repos/${args.owner}/${args.repo}`, { token: tok, apiBaseUrl: base });
						break;
					case "create":
						res = await githubApiRequest("POST", args.owner ? `/orgs/${args.owner}/repos` : "/user/repos", {
							token: tok,
							apiBaseUrl: base,
							body: { name: args.repo, ...(args.payload || {}) }
						});
						break;
					case "fork":
						res = await githubApiRequest("POST", `/repos/${args.owner}/${args.repo}/forks`, { token: tok, apiBaseUrl: base, body: args.payload || {} });
						break;
					case "edit":
						res = await githubApiRequest("PATCH", `/repos/${args.owner}/${args.repo}`, { token: tok, apiBaseUrl: base, body: args.payload || {} });
						break;
					case "delete":
						res = await githubApiRequest("DELETE", `/repos/${args.owner}/${args.repo}`, { token: tok, apiBaseUrl: base });
						break;
					case "branches":
						res = await githubApiRequest("GET", `/repos/${args.owner}/${args.repo}/branches?per_page=100`, { token: tok, apiBaseUrl: base });
						break;
					case "read_file": {
						const ref = args.branch ? `?ref=${encodeURIComponent(args.branch)}` : "";
						res = await githubApiRequest("GET", `/repos/${args.owner}/${args.repo}/contents/${encodeRepoPath(args.path || "")}${ref}`, { token: tok, apiBaseUrl: base });
						if (res.ok && res.data?.content && res.data?.encoding === "base64") {
							res.data.decodedText = Buffer.from(res.data.content, "base64").toString("utf8");
						}
						break;
					}
					case "write_file": {
						const ref = args.branch ? `?ref=${encodeURIComponent(args.branch)}` : "";
						const existing = await githubApiRequest("GET", `/repos/${args.owner}/${args.repo}/contents/${encodeRepoPath(args.path || "")}${ref}`, { token: tok, apiBaseUrl: base });
						const sha = existing.ok && existing.data?.sha ? existing.data.sha : undefined;
						res = await githubApiRequest("PUT", `/repos/${args.owner}/${args.repo}/contents/${encodeRepoPath(args.path || "")}`, {
							token: tok,
							apiBaseUrl: base,
							body: {
								message: args.message || `Update ${args.path}`,
								content: Buffer.from(args.content ?? "", "utf8").toString("base64"),
								...(sha ? { sha } : {}),
								...(args.branch ? { branch: args.branch } : {})
							}
						});
						break;
					}
					case "search":
						res = await githubApiRequest("GET", `/search/repositories?q=${encodeURIComponent(args.query || "")}&per_page=25`, { token: tok, apiBaseUrl: base });
						break;
					case "api":
						res = await githubApiRequest(args.method || "GET", args.path || "/", { token: tok, apiBaseUrl: base, body: args.payload });
						break;
				}
				return suiteResult(Boolean(res?.ok), `github_repo(${args.action}) -> HTTP ${res?.status}`, res?.data);
			},
			presentCall: (args) => ({ card: "generic", title: `GitHub Repo: ${args.action}`, kind: "other" })
		})
	);

	ctx.tools.register(
		defineTool({
			name: "github_collab",
			description: "Manage GitHub Pull Requests, Issues, Comments, Code Reviews, Merges, and Gists directly.",
			parameters: {
				action: {
					type: "string",
					required: true,
					enum: ["issue_list", "issue_create", "issue_comment", "pr_list", "pr_view", "pr_diff", "pr_create", "pr_merge", "gist_create"]
				},
				owner: { type: "string" },
				repo: { type: "string" },
				number: { type: "integer", description: "Issue or PR number." },
				title: { type: "string" },
				body: { type: "string" },
				head: { type: "string", description: "Source branch for pr_create." },
				base: { type: "string", description: "Target branch for pr_create (default main)." },
				state: { type: "string", description: "open | closed | all." },
				mergeMethod: { type: "string", enum: ["merge", "squash", "rebase"] },
				files: { type: "json", description: "Files map for gist_create: { filename: { content: '...' } }" },
				token: { type: "string" }
			},
			output: outputSpec,
			async execute(args) {
				const tok = getToken(args.token);
				const base = config.apiBaseUrl;
				let res;
				switch (args.action) {
					case "issue_list":
						res = await githubApiRequest("GET", `/repos/${args.owner}/${args.repo}/issues?state=${args.state || "open"}&per_page=40`, { token: tok, apiBaseUrl: base });
						break;
					case "issue_create":
						res = await githubApiRequest("POST", `/repos/${args.owner}/${args.repo}/issues`, { token: tok, apiBaseUrl: base, body: { title: args.title, body: args.body || "" } });
						break;
					case "issue_comment":
						res = await githubApiRequest("POST", `/repos/${args.owner}/${args.repo}/issues/${args.number}/comments`, { token: tok, apiBaseUrl: base, body: { body: args.body || "" } });
						break;
					case "pr_list":
						res = await githubApiRequest("GET", `/repos/${args.owner}/${args.repo}/pulls?state=${args.state || "open"}&per_page=40`, { token: tok, apiBaseUrl: base });
						break;
					case "pr_view":
						res = await githubApiRequest("GET", `/repos/${args.owner}/${args.repo}/pulls/${args.number}`, { token: tok, apiBaseUrl: base });
						break;
					case "pr_diff":
						res = await githubApiRequest("GET", `/repos/${args.owner}/${args.repo}/pulls/${args.number}`, {
							token: tok,
							apiBaseUrl: base,
							accept: "application/vnd.github.v3.diff"
						});
						break;
					case "pr_create":
						res = await githubApiRequest("POST", `/repos/${args.owner}/${args.repo}/pulls`, {
							token: tok,
							apiBaseUrl: base,
							body: { title: args.title, body: args.body || "", head: args.head, base: args.base || "main" }
						});
						break;
					case "pr_merge":
						res = await githubApiRequest("PUT", `/repos/${args.owner}/${args.repo}/pulls/${args.number}/merge`, {
							token: tok,
							apiBaseUrl: base,
							body: { merge_method: args.mergeMethod || "squash" }
						});
						break;
					case "gist_create":
						res = await githubApiRequest("POST", "/gists", {
							token: tok,
							apiBaseUrl: base,
							body: { description: args.title || "", public: true, files: args.files || {} }
						});
						break;
				}
				return suiteResult(Boolean(res?.ok), `github_collab(${args.action}) -> HTTP ${res?.status}`, typeof res?.data === "string" ? trimText(res.data) : res?.data);
			},
			presentCall: (args) => ({ card: "generic", title: `GitHub ${args.action}`, kind: "other" })
		})
	);

	ctx.tools.register(
		defineTool({
			name: "github_actions_release",
			description: "Control GitHub Actions workflows/runs/logs and publish/manage GitHub Releases & upload binary release assets directly via bundled gh CLI or REST API.",
			parameters: {
				action: {
					type: "string",
					required: true,
					enum: ["workflows_list", "workflow_dispatch", "runs_list", "run_cancel", "run_rerun", "releases_list", "release_create", "release_upload", "gh_cli"]
				},
				owner: { type: "string" },
				repo: { type: "string" },
				workflow: { type: "string", description: "Workflow filename/ID for workflow_dispatch." },
				ref: { type: "string", description: "Git branch/tag ref (default main)." },
				runId: { type: "integer", description: "Workflow run ID." },
				tag: { type: "string", description: "Release tag name." },
				title: { type: "string", description: "Release title." },
				notes: { type: "string", description: "Release notes markdown." },
				filePath: { type: "string", description: "Local asset file path to upload to a Release." },
				args: { type: "array", items: { type: "string" }, description: "Arbitrary gh CLI arguments when action=gh_cli." },
				token: { type: "string" }
			},
			output: outputSpec,
			async execute(args, exec) {
				const tok = getToken(args.token);
				const base = config.apiBaseUrl;
				if (args.action === "gh_cli") {
					const env = tok ? { GITHUB_TOKEN: tok, GH_TOKEN: tok } : {};
					const res = await runBinary("gh", args.args || ["--help"], { env, timeoutMs: config.timeoutMs, signal: exec.signal });
					return suiteResult(res.ok, `gh ${(args.args || [])[0] || ""} exit=${res.exitCode}`, {
						stdout: trimText(res.stdout),
						stderr: trimText(res.stderr)
					});
				}
				if (args.action === "release_upload") {
					const cwd = await resolveWorkspaceCwd(ctx, exec);
					const fullPath = resolvePathIn(cwd, args.filePath);
					const relRes = await githubApiRequest("GET", `/repos/${args.owner}/${args.repo}/releases/tags/${encodeURIComponent(args.tag)}`, { token: tok, apiBaseUrl: base });
					if (!relRes.ok) return suiteResult(false, `Release tag ${args.tag} not found (HTTP ${relRes.status})`, relRes.data);
					const uploadBase = String(relRes.data.upload_url).replace(/\{.*\}/, "");
					const fileBytes = readFileSync(fullPath);
					const fileName = basename(fullPath);
					const upRes = await githubApiRequest("POST", `${uploadBase}?name=${encodeURIComponent(fileName)}`, {
						token: tok,
						rawBody: fileBytes,
						contentType: "application/octet-stream",
						timeoutMs: 300000
					});
					return suiteResult(upRes.ok, `Upload ${fileName} (${statSync(fullPath).size} bytes) -> HTTP ${upRes.status}`, upRes.data);
				}
				let res;
				switch (args.action) {
					case "workflows_list":
						res = await githubApiRequest("GET", `/repos/${args.owner}/${args.repo}/actions/workflows`, { token: tok, apiBaseUrl: base });
						break;
					case "workflow_dispatch":
						res = await githubApiRequest("POST", `/repos/${args.owner}/${args.repo}/actions/workflows/${encodeURIComponent(args.workflow)}/dispatches`, {
							token: tok,
							apiBaseUrl: base,
							body: { ref: args.ref || "main" }
						});
						break;
					case "runs_list":
						res = await githubApiRequest("GET", `/repos/${args.owner}/${args.repo}/actions/runs?per_page=20`, { token: tok, apiBaseUrl: base });
						break;
					case "run_cancel":
						res = await githubApiRequest("POST", `/repos/${args.owner}/${args.repo}/actions/runs/${args.runId}/cancel`, { token: tok, apiBaseUrl: base });
						break;
					case "run_rerun":
						res = await githubApiRequest("POST", `/repos/${args.owner}/${args.repo}/actions/runs/${args.runId}/rerun`, { token: tok, apiBaseUrl: base });
						break;
					case "releases_list":
						res = await githubApiRequest("GET", `/repos/${args.owner}/${args.repo}/releases?per_page=20`, { token: tok, apiBaseUrl: base });
						break;
					case "release_create":
						res = await githubApiRequest("POST", `/repos/${args.owner}/${args.repo}/releases`, {
							token: tok,
							apiBaseUrl: base,
							body: { tag_name: args.tag, name: args.title || args.tag, body: args.notes || "" }
						});
						break;
				}
				return suiteResult(Boolean(res?.ok), `${args.action} -> HTTP ${res?.status}`, res?.data);
			},
			presentCall: (args) => ({ card: "generic", title: `GitHub ${args.action}`, kind: "other" })
		})
	);
}
