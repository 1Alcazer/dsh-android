import { execFile } from "node:child_process";
import { existsSync, mkdirSync } from "node:fs";
import { isAbsolute, join, resolve } from "node:path";
import { promisify } from "node:util";

const execFileAsync = promisify(execFile);

const LIB_FALLBACK_MAP = {
	gh: "libgh_cli.so",
	ssh: "libssh_cli.so",
	"ssh-keygen": "libssh_keygen.so",
	scp: "libscp_cli.so",
	sftp: "libsftp_cli.so",
	git: "libgit.so",
	curl: "libcurl_cli.so",
	jq: "libjq_cli.so",
	zip: "libzip_cli.so",
	unzip: "libunzip_cli.so",
	ffmpeg: "libffmpeg_cli.so",
	ffprobe: "libffprobe_cli.so",
	openscad: "libopenscad_cli.so",
	"dsh-cad-convert": "libdsh_cad_convert.so",
	rizin: "librizin_cli.so",
	"rz-bin": "librz_bin_cli.so",
	"rz-asm": "librz_asm_cli.so",
	"rz-diff": "librz_diff_cli.so",
	"rz-ax": "librz_ax_cli.so",
	"rz-find": "librz_find_cli.so",
	"rz-hash": "librz_hash_cli.so",
	yara: "libyara_cli.so",
	"dsh-ctl": "libdsh_ctl.so",
	rish: "libdsh_ctl.so",
	strings: "libbusybox_cli.so",
	adb: "libadb.so"
};

/** Resolve an ARM64 Bionic binary from PATH or DSH_NATIVE_LIB_DIR fallback. */
export function resolveBin(name) {
	const pathDirs = (process.env.PATH || "").split(":").filter(Boolean);
	for (const dir of pathDirs) {
		const cand = join(dir, name);
		if (existsSync(cand)) return cand;
	}
	const nativeDir = process.env.DSH_NATIVE_LIB_DIR;
	if (nativeDir) {
		const mapped = LIB_FALLBACK_MAP[name];
		if (mapped) {
			const cand = join(nativeDir, mapped);
			if (existsSync(cand)) return cand;
		}
	}
	return name;
}

/** Resolve the agent's active workspace directory safely when workingDirectory is present. */
export async function resolveWorkspaceCwd(ctx, exec, explicitCwd) {
	if (explicitCwd && typeof explicitCwd === "string" && explicitCwd.trim() !== "") {
		return resolve(explicitCwd.trim());
	}
	const wdSvc = ctx?.get?.("workingDirectory");
	if (wdSvc && exec?.agent) {
		try {
			return await wdSvc.ensure(exec.agent, exec.signal);
		} catch {
		}
	}
	return process.env.DSH_DEFAULT_WORKSPACE || process.cwd();
}

/** Resolve or create an isolated per-suite sandbox directory inside $DSH_SANDBOX_ROOT. */
export function ensureSandboxDir(suiteName, subdir = "") {
	const root =
		process.env.DSH_SANDBOX_ROOT ||
		join(process.env.DSH_HOME || process.env.HOME || "/tmp", "sandboxes");
	const base = join(root, suiteName);
	const full = subdir ? join(base, subdir) : base;
	mkdirSync(full, { recursive: true });
	return full;
}

/** Resolve a target path against cwd without blocking unrestricted access. */
export function resolvePathIn(cwd, target) {
	if (!target) return cwd;
	return isAbsolute(target) ? target : resolve(cwd, target);
}

/** Execute a native Bionic CLI tool with structured result & cancellation support. */
export async function runBinary(binName, args = [], opts = {}) {
	const binPath = resolveBin(binName);
	const started = Date.now();
	const env = {
		...process.env,
		...(opts.env || {})
	};
	if (process.env.DSH_NATIVE_LIB_DIR) {
		env.LD_LIBRARY_PATH = env.LD_LIBRARY_PATH
			? `${process.env.DSH_NATIVE_LIB_DIR}:${env.LD_LIBRARY_PATH}`
			: process.env.DSH_NATIVE_LIB_DIR;
	}
	try {
		const { stdout, stderr } = await execFileAsync(binPath, args, {
			cwd: opts.cwd || process.cwd(),
			env,
			timeout: opts.timeoutMs ?? 120000,
			maxBuffer: opts.maxBufferBytes ?? 16 * 1024 * 1024,
			signal: opts.signal,
			encoding: "utf8"
		});
		return {
			ok: true,
			exitCode: 0,
			durationMs: Date.now() - started,
			stdout: (stdout || "").trimEnd(),
			stderr: (stderr || "").trimEnd(),
			bin: binPath
		};
	} catch (err) {
		const killed = Boolean(err?.killed || err?.name === "AbortError");
		return {
			ok: false,
			exitCode: typeof err?.code === "number" ? err.code : 1,
			killed,
			durationMs: Date.now() - started,
			stdout: (typeof err?.stdout === "string" ? err.stdout : "").trimEnd(),
			stderr: (typeof err?.stderr === "string" ? err.stderr : err?.message || String(err)).trimEnd(),
			bin: binPath
		};
	}
}

/** Shared output schema compatible with DSH native & PTC tool registries. */
export function suiteOutputSpec(customRender) {
	return {
		schema: {
			type: "object",
			additionalProperties: false,
			properties: {
				ok: { type: "boolean", required: true },
				summary: { type: "string", required: true },
				data: { type: "json", description: "Structured payload emitted by the suite tool" }
			}
		},
		render:
			customRender ||
			((_args, value) => [
				{
					type: "text",
					text: value.data !== undefined
						? `${value.summary}\n\n${JSON.stringify(value.data, null, 2)}`
						: value.summary
				}
			])
	};
}

/** Construct canonical suite result payload. */
export function suiteResult(ok, summary, data) {
	return data === undefined ? { ok: Boolean(ok), summary } : { ok: Boolean(ok), summary, data };
}

/** Truncate oversized text output gracefully for model context safety. */
export function trimText(text, maxChars = 24000) {
	if (typeof text !== "string" || text.length <= maxChars) return text || "";
	const half = Math.floor(maxChars * 0.65);
	const tail = Math.floor(maxChars * 0.25);
	return `${text.slice(0, half)}\n\n... [truncated ${text.length - half - tail} chars] ...\n\n${text.slice(-tail)}`;
}
