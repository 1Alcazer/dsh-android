import { copyFileSync, existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from "node:fs";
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

export const name = "plugin-re";
export const inject = ["tools"];
export const Config = z.object({
	timeoutMs: z.number().default(180000)
}).default({});

function rizinPrefix() {
	return process.env.RZ_PREFIX || "";
}

function rizinArgsFor(binaryPath, commands, writable = false) {
	const args = ["-q", "-e", "scr.color=0", "-e", "scr.interactive=false"];
	if (writable) args.push("-w");
	if (rizinPrefix()) args.push("-e", `dir.prefix=${rizinPrefix()}`);
	if (process.env.TMPDIR) args.push("-e", `dir.tmp=${process.env.TMPDIR}`);
	for (const cmd of commands) {
		args.push("-c", cmd);
	}
	args.push(binaryPath);
	return args;
}

export async function apply(ctx, config) {
	const outputSpec = suiteOutputSpec();

	ctx.tools.register(
		defineTool({
			name: "re_triage",
			description: "Static reverse engineering triage via bundled Rizin rz-bin / rz-hash / unzip: headers, arch, PIE/RELRO/NX/Canary mitigations, sections, imports, exports, libraries, strings, hashes, or APK ZIP layout.",
			parameters: {
				targetFile: { type: "string", required: true, description: "Target binary, .so, .apk, .dex, .exe, .dll, .macho, or .wasm." },
				mode: { type: "string", enum: ["summary", "sections", "imports", "exports", "strings", "apk_entries"], description: "Inspection scope (default summary)." },
				filter: { type: "string", description: "Optional substring filter for strings/symbols." }
			},
			output: outputSpec,
			async execute(args, exec) {
				const cwd = await resolveWorkspaceCwd(ctx, exec);
				const file = resolvePathIn(cwd, args.targetFile);
				if (!existsSync(file)) throw new ToolArgsError([`File not found: ${file}`]);
				const mode = args.mode || "summary";

				if (mode === "apk_entries") {
					const z = await runBinary("unzip", ["-l", file], { signal: exec.signal });
					return suiteResult(z.ok, `ZIP/APK entries for ${basename(file)}`, { entries: trimText(z.stdout) });
				}

				if (mode === "strings") {
					const st = await runBinary("rz-bin", ["-zz", file], { signal: exec.signal });
					let lines = st.stdout.split("\n");
					if (args.filter) {
						const needle = args.filter.toLowerCase();
						lines = lines.filter((l) => l.toLowerCase().includes(needle));
					}
					return suiteResult(st.ok, `Extracted ${lines.length} strings from ${basename(file)}`, {
						strings: trimText(lines.join("\n"))
					});
				}

				const flagMap = {
					summary: ["-I", "-l"],
					sections: ["-S"],
					imports: ["-i"],
					exports: ["-E"]
				}[mode];

				const binRes = await runBinary("rz-bin", ["-j", ...flagMap, file], { signal: exec.signal });
				const hashRes = mode === "summary"
					? await runBinary("rz-hash", ["-a", "sha256", file], { signal: exec.signal })
					: null;
				let parsed;
				try {
					parsed = JSON.parse(binRes.stdout);
				} catch {
					parsed = trimText(binRes.stdout);
				}
				return suiteResult(binRes.ok, `re_triage(${mode}) on ${basename(file)}`, {
					file,
					sizeBytes: statSync(file).size,
					sha256: hashRes?.stdout?.trim() || undefined,
					analysis: parsed
				});
			},
			presentCall: (args) => ({ card: "generic", title: `RE Triage ${basename(args.targetFile)}`, kind: "read" })
		})
	);

	ctx.tools.register(
		defineTool({
			name: "re_disasm",
			description: "Analyze functions, control-flow graphs (agfj), call/string summaries (pdsf), disassembly (pdf/pd), xrefs, and ESIL in any ELF/PE/Mach-O/DEX/firmware binary using Rizin 0.9.1.",
			parameters: {
				targetFile: { type: "string", required: true, description: "Target binary file." },
				action: { type: "string", required: true, enum: ["functions", "disasm_function", "function_cfg", "function_summary", "disasm_addr", "xrefs_to", "raw_cmds"] },
				addressOrSymbol: { type: "string", description: "Function name, symbol (e.g. 'main' or 'sym.foo'), or hex address ('0x1234')." },
				count: { type: "integer", description: "Instruction count for disasm_addr (default 40)." },
				analyzeAll: { type: "boolean", description: "Run full aaa analysis before querying (default true for functions/xrefs)." },
				cmds: { type: "array", items: { type: "string" }, description: "Custom Rizin commands when action=raw_cmds." },
				filter: { type: "string", description: "Optional symbol/function filter." }
			},
			output: outputSpec,
			async execute(args, exec) {
				const cwd = await resolveWorkspaceCwd(ctx, exec);
				const file = resolvePathIn(cwd, args.targetFile);
				if (!existsSync(file)) throw new ToolArgsError([`File not found: ${file}`]);
				const aa = args.analyzeAll === false ? "aa" : "aaa";
				let cmds;
				if (args.action === "functions") {
					cmds = [aa, "aflj"];
				} else if (args.action === "disasm_function") {
					if (!args.addressOrSymbol) throw new ToolArgsError(["addressOrSymbol required"]);
					cmds = [aa, `s ${args.addressOrSymbol}`, "pdf"];
				} else if (args.action === "function_cfg") {
					if (!args.addressOrSymbol) throw new ToolArgsError(["addressOrSymbol required"]);
					cmds = [aa, `s ${args.addressOrSymbol}`, "agfj"];
				} else if (args.action === "function_summary") {
					if (!args.addressOrSymbol) throw new ToolArgsError(["addressOrSymbol required"]);
					cmds = [aa, `s ${args.addressOrSymbol}`, "pdsf"];
				} else if (args.action === "disasm_addr") {
					if (!args.addressOrSymbol) throw new ToolArgsError(["addressOrSymbol required"]);
					cmds = [`s ${args.addressOrSymbol}`, `pd ${args.count ?? 40}`];
				} else if (args.action === "xrefs_to") {
					if (!args.addressOrSymbol) throw new ToolArgsError(["addressOrSymbol required"]);
					cmds = [aa, `axtj @ ${args.addressOrSymbol}`];
				} else {
					cmds = args.cmds?.length ? args.cmds : ["iI"];
				}
				const res = await runBinary("rizin", rizinArgsFor(file, cmds), { timeoutMs: config.timeoutMs, signal: exec.signal });
				let output = res.stdout;
				if (args.action === "functions") {
					try {
						let fns = JSON.parse(output);
						if (args.filter) {
							const needle = args.filter.toLowerCase();
							fns = fns.filter((f) => String(f.name || "").toLowerCase().includes(needle));
						}
						output = fns.slice(0, 200).map((f) => ({
							name: f.name,
							offset: `0x${Number(f.offset || 0).toString(16)}`,
							size: f.size,
							cc: f.cc
						}));
					} catch {
						output = trimText(output);
					}
				} else {
					output = trimText(output);
				}
				return suiteResult(res.ok, `re_disasm(${args.action}) on ${basename(file)}`, {
					output,
					stderr: trimText(res.stderr, 2000)
				});
			},
			presentCall: (args) => ({ card: "generic", title: `Rizin ${args.action}: ${basename(args.targetFile)}`, kind: "read" })
		})
	);

	ctx.tools.register(
		defineTool({
			name: "re_asm_diff_patch",
			description: "Assemble/disassemble instructions (rz-asm), search byte patterns/ROP gadgets (rz-find), diff two binaries (rz-diff), or apply safe copy-on-sandbox binary patches inside $DSH_SANDBOX_ROOT/re/.",
			parameters: {
				action: { type: "string", required: true, enum: ["asm", "disasm", "find_hex", "find_str", "diff", "patch_sandbox"] },
				arch: { type: "string", description: "Architecture (arm, x86, riscv, mips, dalvik; default arm)." },
				bits: { type: "integer", description: "Bit width (16, 32, 64; default 64)." },
				input: { type: "string", description: "Assembly instructions, hex bytes, string pattern, or file path." },
				targetFile: { type: "string", description: "Primary binary path (for find_*/diff/patch_sandbox)." },
				secondFile: { type: "string", description: "Second binary path (for diff)." },
				patchOffset: { type: "string", description: "Hex offset or address to patch (for patch_sandbox)." },
				patchHex: { type: "string", description: "Hex bytes to write at patchOffset." }
			},
			output: outputSpec,
			async execute(args, exec) {
				const cwd = await resolveWorkspaceCwd(ctx, exec);
				const arch = args.arch || "arm";
				const bits = String(args.bits ?? 64);
				if (args.action === "asm") {
					const r = await runBinary("rz-asm", ["-a", arch, "-b", bits, args.input || "nop"], { signal: exec.signal });
					return suiteResult(r.ok, `Assembled (${arch}/${bits})`, { hex: r.stdout.trim(), stderr: r.stderr });
				}
				if (args.action === "disasm") {
					const r = await runBinary("rz-asm", ["-a", arch, "-b", bits, "-d", args.input || "1f2003d5"], { signal: exec.signal });
					return suiteResult(r.ok, `Disassembled (${arch}/${bits})`, { asm: r.stdout.trim(), stderr: r.stderr });
				}
				const f1 = resolvePathIn(cwd, args.targetFile);
				if (args.action === "find_hex" || args.action === "find_str") {
					const flag = args.action === "find_hex" ? "-x" : "-s";
					const r = await runBinary("rz-find", [flag, args.input || "", f1], { signal: exec.signal });
					return suiteResult(r.ok, `rz-find (${args.action}) on ${basename(f1)}`, { hits: trimText(r.stdout) });
				}
				if (args.action === "diff") {
					const f2 = resolvePathIn(cwd, args.secondFile);
					const r = await runBinary("rz-diff", ["-j", "-C", f1, f2], { timeoutMs: config.timeoutMs, signal: exec.signal });
					return suiteResult(true, `Diff ${basename(f1)} vs ${basename(f2)}`, trimText(r.stdout || r.stderr));
				}
				// Safe copy-before-patch inside isolated RE sandbox
				const sb = ensureSandboxDir("re", "patched");
				const patchedPath = join(sb, `${basename(f1)}.patched-${Date.now()}`);
				copyFileSync(f1, patchedPath);
				const cmds = [`s ${args.patchOffset}`, `wx ${args.patchHex}`, "q"];
				const pRes = await runBinary("rizin", rizinArgsFor(patchedPath, cmds, true), { signal: exec.signal });
				return suiteResult(pRes.ok, `Patched copy created at ${patchedPath}`, {
					patchedPath,
					offset: args.patchOffset,
					bytesHex: args.patchHex,
					stderr: trimText(pRes.stderr)
				});
			},
			presentCall: (args) => ({ card: "generic", title: `RE ${args.action}`, kind: "execute" })
		})
	);

	ctx.tools.register(
		defineTool({
			name: "re_yara",
			description: "Compile YARA rules inline or from file and scan binaries, APKs, or workspace trees using bundled Bionic ARM64 YARA 4.6.",
			parameters: {
				ruleText: { type: "string", description: "Inline YARA rule source text." },
				ruleFile: { type: "string", description: "Existing .yar rule file path." },
				targetPath: { type: "string", required: true, description: "Target binary or directory to scan." },
				recursive: { type: "boolean", description: "Recursively scan directory targets." },
				showStrings: { type: "boolean", description: "Print matching byte offsets & strings (default true)." }
			},
			output: outputSpec,
			async execute(args, exec) {
				const cwd = await resolveWorkspaceCwd(ctx, exec);
				let rulePath = args.ruleFile ? resolvePathIn(cwd, args.ruleFile) : "";
				if (!rulePath) {
					if (!args.ruleText) throw new ToolArgsError(["Provide ruleText or ruleFile"]);
					rulePath = join(ensureSandboxDir("re", "yara"), `rule-${Date.now()}.yar`);
					writeFileSync(rulePath, args.ruleText, "utf8");
				}
				const target = resolvePathIn(cwd, args.targetPath);
				const yArgs = [];
				if (args.recursive) yArgs.push("-r");
				if (args.showStrings !== false) yArgs.push("-s");
				yArgs.push(rulePath, target);
				const r = await runBinary("yara", yArgs, { timeoutMs: config.timeoutMs, signal: exec.signal });
				const matches = r.stdout ? r.stdout.split("\n").filter(Boolean) : [];
				return suiteResult(r.ok, `YARA scan on ${basename(target)}: ${matches.length} match line(s)`, {
					matches: matches.slice(0, 500),
					stderr: trimText(r.stderr)
				});
			},
			presentCall: (args) => ({ card: "generic", title: `YARA Scan ${basename(args.targetPath)}`, kind: "read" })
		})
	);

	ctx.tools.register(
		defineTool({
			name: "re_sandbox",
			description: "Execute binary instrumentation or dynamic analysis inside an isolated RE sandbox ($DSH_SANDBOX_ROOT/re locally, or W^X-free /data/local/tmp/dsh-re-sandbox with uid=2000 shell privileges via dsh-ctl sys when Shizuku/ADB is connected).",
			parameters: {
				action: { type: "string", required: true, enum: ["status", "stage_sample", "run_sys_sandbox", "clean"] },
				samplePath: { type: "string", description: "Sample binary or script to copy into RE sandbox." },
				command: { type: "string", description: "Command to execute inside uid=2000 /data/local/tmp/dsh-re-sandbox." }
			},
			output: outputSpec,
			async execute(args, exec) {
				const sb = ensureSandboxDir("re", "samples");
				if (args.action === "status") {
					const st = await runBinary("dsh-ctl", ["status"], { signal: exec.signal });
					const ghidraCandidates = [
						process.env.GHIDRA_HEADLESS_BIN,
						process.env.GHIDRA_HOME ? join(process.env.GHIDRA_HOME, "support", "analyzeHeadless") : "",
						"/data/user/0/com.agy/files/usr/opt/ghidra/ghidra_12.1.4_PUBLIC/support/analyzeHeadless"
					].filter(Boolean);
					const ghidraPath = ghidraCandidates.find((p) => existsSync(p)) || null;
					return suiteResult(true, "RE Sandbox telemetry", {
						localSandboxDir: sb,
						remoteShellSandbox: "/data/local/tmp/dsh-re-sandbox",
						bundledEngine: "Rizin 0.9.1 (rz-bin, rz-asm, rz-find, rz-diff, rz-hash, pdf/agfj/pdsf/ESIL) + YARA 4.6",
						externalGhidraHeadless: ghidraPath,
						dshCtlStatus: st.stdout || st.stderr
					});
				}
				if (args.action === "clean") {
					await runBinary("dsh-ctl", ["sys", "rm -rf /data/local/tmp/dsh-re-sandbox"], { signal: exec.signal });
					return suiteResult(true, "Cleaned remote /data/local/tmp/dsh-re-sandbox");
				}
				const cwd = await resolveWorkspaceCwd(ctx, exec);
				if (args.action === "stage_sample") {
					const src = resolvePathIn(cwd, args.samplePath);
					const dst = join(sb, basename(src));
					copyFileSync(src, dst);
					const h = await runBinary("rz-hash", ["-a", "sha256", dst], { signal: exec.signal });
					return suiteResult(true, `Staged sample in RE sandbox: ${dst}`, { dst, sha256: h.stdout.trim() });
				}
				const cmd = args.command || "id; uname -a";
				const wrapped = `mkdir -p /data/local/tmp/dsh-re-sandbox && cd /data/local/tmp/dsh-re-sandbox && ${cmd}`;
				const r = await runBinary("dsh-ctl", ["sys", wrapped], { timeoutMs: config.timeoutMs, signal: exec.signal });
				return suiteResult(r.ok, `uid=2000 RE sandbox run exit=${r.exitCode}`, {
					stdout: trimText(r.stdout),
					stderr: trimText(r.stderr)
				});
			},
			presentCall: (args) => ({ card: "generic", title: `RE Sandbox: ${args.action}`, kind: "execute" })
		})
	);
}
