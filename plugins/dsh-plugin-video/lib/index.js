import { copyFileSync, existsSync, mkdirSync, readdirSync, rmSync, statSync, writeFileSync } from "node:fs";
import { basename, dirname, join } from "node:path";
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

export const name = "plugin-video";
export const inject = ["tools"];
export const Config = z.object({
	timeoutMs: z.number().default(300000)
}).default({});

export async function apply(ctx, config) {
	const outputSpec = suiteOutputSpec();

	ctx.tools.register(
		defineTool({
			name: "video_probe",
			description: "Inspect video/audio/image metadata in full structured JSON via native ARM64 ffprobe (codecs, resolution, fps, bitrate, duration, pixel format, chapters, HDR tags).",
			parameters: {
				inputFile: { type: "string", required: true, description: "Media file path." }
			},
			output: outputSpec,
			async execute(args, exec) {
				const cwd = await resolveWorkspaceCwd(ctx, exec);
				const file = resolvePathIn(cwd, args.inputFile);
				const res = await runBinary(
					"ffprobe",
					["-v", "quiet", "-print_format", "json", "-show_format", "-show_streams", "-show_chapters", file],
					{ signal: exec.signal }
				);
				if (!res.ok) return suiteResult(false, `ffprobe failed: ${res.stderr}`, res);
				const parsed = JSON.parse(res.stdout);
				return suiteResult(true, `Probed ${basename(file)}`, parsed);
			},
			presentCall: (args) => ({ card: "generic", title: `Probe ${basename(args.inputFile)}`, kind: "read" })
		})
	);

	ctx.tools.register(
		defineTool({
			name: "video_edit",
			description: "Nonlinear video & audio editing via bundled FFmpeg 9.1 (H.264/HEVC/AV1/VP9/Opus/ASS): trim, concat, xfade transitions, crop/scale/rotate, speed/reverse, audio mixing/normalization, PiP overlay, burn subtitles, or export GIF.",
			parameters: {
				operation: {
					type: "string",
					required: true,
					enum: ["trim", "concat", "crop_scale", "speed", "audio_mix", "overlay_pip", "subtitles", "transcode", "gif"]
				},
				inputs: { type: "array", items: { type: "string" }, required: true, description: "Input media path(s)." },
				outputFile: { type: "string", required: true, description: "Output media file path." },
				startSec: { type: "string", description: "Start time for trim (e.g. '00:00:05' or '5.5')." },
				durationSec: { type: "string", description: "Duration or end duration for trim." },
				width: { type: "integer", description: "Target width for scale/gif (-1 preserves aspect)." },
				height: { type: "integer", description: "Target height for scale (-1 preserves aspect)." },
				crop: { type: "string", description: "FFmpeg crop rect 'w:h:x:y'." },
				speedFactor: { type: "number", description: "Playback speed multiplier (e.g. 2.0 or 0.5)." },
				transition: { type: "string", description: "Optional xfade transition between 2 clips (fade, wipeleft, slideup, circleopen)." },
				transitionDur: { type: "number", description: "Transition duration in seconds (default 0.8)." },
				pipPos: { type: "string", description: "Overlay x:y position (default 'W-w-24:H-h-24')." },
				subtitleFile: { type: "string", description: "SRT/ASS subtitle file for subtitles op." },
				codec: { type: "string", description: "Video codec preset (libx264, libx265, libvpx-vp9, copy)." },
				crf: { type: "integer", description: "Quality CRF (default 20)." },
				audioVolume: { type: "number", description: "Secondary audio volume multiplier (default 0.35)." },
				sandbox: { type: "boolean", description: "Write output inside isolated video sandbox when relative path." }
			},
			output: outputSpec,
			async execute(args, exec) {
				if (!args.inputs?.length) throw new ToolArgsError(["At least one input file required"]);
				const cwd = args.sandbox ? ensureSandboxDir("video", "renders") : await resolveWorkspaceCwd(ctx, exec);
				const ins = args.inputs.map((p) => resolvePathIn(cwd, p));
				const out = resolvePathIn(cwd, args.outputFile);
				mkdirSync(join(out, ".."), { recursive: true });
				const vcodec = args.codec || "libx264";
				const crf = String(args.crf ?? 20);
				let ffArgs = ["-y"];

				switch (args.operation) {
					case "trim":
						if (args.startSec) ffArgs.push("-ss", args.startSec);
						ffArgs.push("-i", ins[0]);
						if (args.durationSec) ffArgs.push("-t", args.durationSec);
						ffArgs.push("-c", args.codec === "copy" ? "copy" : vcodec);
						if (args.codec !== "copy") ffArgs.push("-crf", crf, "-preset", "veryfast", "-c:a", "aac");
						break;
					case "concat": {
						if (args.transition && ins.length === 2) {
							const td = args.transitionDur ?? 0.8;
							ffArgs.push(
								"-i", ins[0], "-i", ins[1],
								"-filter_complex", `[0:v][1:v]xfade=transition=${args.transition}:duration=${td}:offset=2[v];[0:a][1:a]acrossfade=d=${td}[a]`,
								"-map", "[v]", "-map", "[a]", "-c:v", vcodec, "-crf", crf
							);
						} else {
							const listFile = join(ensureSandboxDir("video", "tmp"), `concat-${Date.now()}.txt`);
							writeFileSync(listFile, ins.map((p) => `file '${p.replace(/'/g, "'\\''")}'`).join("\n"), "utf8");
							ffArgs.push("-f", "concat", "-safe", "0", "-i", listFile, "-c", args.codec === "copy" ? "copy" : vcodec);
							if (args.codec !== "copy") ffArgs.push("-crf", crf, "-c:a", "aac");
						}
						break;
					}
					case "crop_scale": {
						const filters = [];
						if (args.crop) filters.push(`crop=${args.crop}`);
						if (args.width || args.height) filters.push(`scale=${args.width ?? -2}:${args.height ?? -2}`);
						ffArgs.push("-i", ins[0], ...(filters.length ? ["-vf", filters.join(",")] : []), "-c:v", vcodec, "-crf", crf, "-c:a", "copy");
						break;
					}
					case "speed": {
						const spd = Math.max(0.25, Math.min(8, args.speedFactor || 1.5));
						const inv = (1 / spd).toFixed(4);
						ffArgs.push("-i", ins[0], "-filter:v", `setpts=${inv}*PTS`, "-filter:a", `atempo=${Math.min(2, Math.max(0.5, spd))}`, "-c:v", vcodec, "-crf", crf);
						break;
					}
					case "audio_mix":
						if (ins.length < 2) throw new ToolArgsError(["audio_mix requires 2 inputs [video, music_or_voice]"]);
						ffArgs.push(
							"-i", ins[0], "-i", ins[1],
							"-filter_complex", `[1:a]volume=${args.audioVolume ?? 0.35}[a1];[0:a][a1]amix=inputs=2:duration=first:dropout_transition=2[aout]`,
							"-map", "0:v", "-map", "[aout]", "-c:v", "copy", "-c:a", "aac", "-shortest"
						);
						break;
					case "overlay_pip":
						if (ins.length < 2) throw new ToolArgsError(["overlay_pip requires 2 inputs [base, overlay]"]);
						ffArgs.push(
							"-i", ins[0], "-i", ins[1],
							"-filter_complex", `[1:v]scale=${args.width ?? 320}:${args.height ?? -1}[ov];[0:v][ov]overlay=${args.pipPos || "W-w-24:H-h-24"}[v]`,
							"-map", "[v]", "-map", "0:a?", "-c:v", vcodec, "-crf", crf, "-c:a", "copy"
						);
						break;
					case "subtitles": {
						const sub = resolvePathIn(cwd, args.subtitleFile || ins[1]);
						ffArgs.push("-i", ins[0], "-vf", `subtitles='${sub.replace(/'/g, "'\\''")}'`, "-c:v", vcodec, "-crf", crf, "-c:a", "copy");
						break;
					}
					case "transcode":
						ffArgs.push("-i", ins[0], "-c:v", vcodec, "-crf", crf, "-preset", "veryfast", "-c:a", "aac");
						break;
					case "gif":
						ffArgs.push(
							"-i", ins[0],
							"-vf", `fps=15,scale=${args.width ?? 480}:-1:flags=lanczos,split[s0][s1];[s0]palettegen[p];[s1][p]paletteuse`
						);
						break;
				}
				ffArgs.push(out);
				const res = await runBinary("ffmpeg", ffArgs, { cwd, timeoutMs: config.timeoutMs, signal: exec.signal });
				return suiteResult(
					res.ok && existsSync(out),
					`video_edit(${args.operation}) -> ${res.ok ? `${basename(out)} (${statSync(out).size} bytes)` : `failed exit=${res.exitCode}`}`,
					{ outputFile: out, bytes: existsSync(out) ? statSync(out).size : 0, stderr: trimText(res.stderr, 6000) }
				);
			},
			presentCall: (args) => ({ card: "generic", title: `Video ${args.operation}`, kind: "execute" })
		})
	);

	ctx.tools.register(
		defineTool({
			name: "video_filtergraph",
			description: "Run any custom FFmpeg filter_complex graph or raw CLI pipeline for pro color grading, vidstab stabilization, split-screens, waveform/spectrogram overlays, or custom encoding.",
			parameters: {
				args: { type: "array", items: { type: "string" }, required: true, description: "FFmpeg CLI arguments (auto-prepends -y if omitted)." },
				cwd: { type: "string" }
			},
			output: outputSpec,
			async execute(args, exec) {
				const cwd = await resolveWorkspaceCwd(ctx, exec, args.cwd);
				const ffArgs = args.args[0] === "-y" ? args.args : ["-y", ...args.args];
				const res = await runBinary("ffmpeg", ffArgs, { cwd, timeoutMs: config.timeoutMs, signal: exec.signal });
				return suiteResult(res.ok, `ffmpeg filtergraph exit=${res.exitCode} (${res.durationMs}ms)`, {
					stderr: trimText(res.stderr, 8000),
					stdout: trimText(res.stdout, 4000)
				});
			},
			presentCall: () => ({ card: "generic", title: "FFmpeg Custom Filtergraph", kind: "execute" })
		})
	);

	ctx.tools.register(
		defineTool({
			name: "video_frames",
			description: "Extract individual frames, generate a tiled storyboard contact sheet, or compile image sequences into an MP4/WebM clip.",
			parameters: {
				action: { type: "string", required: true, enum: ["extract_frame", "contact_sheet", "images_to_video"] },
				input: { type: "string", required: true, description: "Video path (or printf pattern like 'frame_%04d.png' for images_to_video)." },
				output: { type: "string", required: true, description: "Output image or video path." },
				timestampSec: { type: "string", description: "Seek timestamp for extract_frame (default '1.0')." },
				fps: { type: "number", description: "Sampling or output frame rate (default 30 for images_to_video, 0.5 for contact_sheet)." },
				grid: { type: "string", description: "Tile columnsxrows for contact_sheet (default '4x3')." },
				audioFile: { type: "string", description: "Optional audio track for images_to_video." }
			},
			output: outputSpec,
			async execute(args, exec) {
				const cwd = await resolveWorkspaceCwd(ctx, exec);
				const inPath = resolvePathIn(cwd, args.input);
				const outPath = resolvePathIn(cwd, args.output);
				mkdirSync(join(outPath, ".."), { recursive: true });
				let ffArgs;
				if (args.action === "extract_frame") {
					ffArgs = ["-y", "-ss", args.timestampSec || "1.0", "-i", inPath, "-frames:v", "1", outPath];
				} else if (args.action === "contact_sheet") {
					ffArgs = ["-y", "-i", inPath, "-vf", `fps=${args.fps ?? 0.5},scale=320:-1,tile=${args.grid || "4x3"}`, "-frames:v", "1", outPath];
				} else {
					ffArgs = ["-y", "-framerate", String(args.fps ?? 30), "-i", inPath];
					if (args.audioFile) ffArgs.push("-i", resolvePathIn(cwd, args.audioFile), "-c:a", "aac", "-shortest");
					ffArgs.push("-c:v", "libx264", "-pix_fmt", "yuv420p", outPath);
				}
				const res = await runBinary("ffmpeg", ffArgs, { cwd, timeoutMs: config.timeoutMs, signal: exec.signal });
				return suiteResult(res.ok, `${args.action} -> ${basename(outPath)}`, {
					outputFile: outPath,
					bytes: existsSync(outPath) ? statSync(outPath).size : 0,
					stderr: trimText(res.stderr, 5000)
				});
			},
			presentCall: (args) => ({ card: "generic", title: `Video Frames: ${args.action}`, kind: "execute" })
		})
	);

	ctx.tools.register(
		defineTool({
			name: "photo_edit",
			description: "Non-destructive photo & raster image editing via bundled FFmpeg 9.1 (PNG, JPG, WebP, BMP, TIFF, AVIF): resize, crop, rotate/flip, brightness/contrast/saturation, blur, sharpen, grayscale/sepia, watermark text, or format conversion.",
			parameters: {
				inputFile: { type: "string", required: true, description: "Source image path." },
				outputFile: { type: "string", required: true, description: "Destination image path (.png, .jpg, .webp, .avif, .bmp)." },
				resize: { type: "string", description: "Target W:H (e.g. '1280:-1' or '1024:1024')." },
				crop: { type: "string", description: "FFmpeg crop rectangle 'w:h:x:y'." },
				rotate: { type: "string", description: "Clockwise rotation angle: '90', '180', '270', '-90', or degrees." },
				flip: { type: "string", enum: ["h", "v", "hv"], description: "Flip horizontally, vertically, or both." },
				brightness: { type: "number", description: "Brightness offset (-1.0 to 1.0, default 0)." },
				contrast: { type: "number", description: "Contrast multiplier (e.g. 1.2, default 1)." },
				saturation: { type: "number", description: "Saturation multiplier (0 = monochrome, 1 = normal, 1.5 = vivid)." },
				blur: { type: "number", description: "Gaussian blur sigma (e.g. 2.5)." },
				sharpen: { type: "boolean", description: "Apply unsharp sharpening filter." },
				grayscale: { type: "boolean", description: "Convert image to grayscale." },
				sepia: { type: "boolean", description: "Apply warm sepia tone curve." },
				textOverlay: { type: "string", description: "Optional watermark/caption text via drawtext + fontconfig." },
				textPos: { type: "string", description: "drawtext 'x:y' position (default '24:24')." },
				quality: { type: "integer", description: "Encoder quality (1-100, default 92 for JPG/WebP)." },
				sandbox: { type: "boolean", description: "Resolve output inside isolated media sandbox if relative path." }
			},
			output: outputSpec,
			async execute(args, exec) {
				const cwd = args.sandbox ? ensureSandboxDir("video", "renders") : await resolveWorkspaceCwd(ctx, exec);
				const inPath = resolvePathIn(cwd, args.inputFile);
				const outPath = resolvePathIn(cwd, args.outputFile);
				mkdirSync(dirname(outPath), { recursive: true });
				const filters = [];
				if (args.crop) filters.push(`crop=${args.crop}`);
				if (args.resize) filters.push(`scale=${args.resize}`);
				if (args.rotate === "90") filters.push("transpose=1");
				else if (args.rotate === "-90" || args.rotate === "270") filters.push("transpose=2");
				else if (args.rotate === "180") filters.push("transpose=1,transpose=1");
				else if (args.rotate) {
					const rad = Number(args.rotate) * Math.PI / 180;
					if (Number.isFinite(rad)) filters.push(`rotate=${rad.toFixed(6)}`);
				}
				if (args.flip === "h" || args.flip === "hv") filters.push("hflip");
				if (args.flip === "v" || args.flip === "hv") filters.push("vflip");
				if (args.brightness !== void 0 || args.contrast !== void 0 || args.saturation !== void 0) {
					const b = args.brightness ?? 0;
					const c = args.contrast ?? 1;
					const s = args.saturation ?? 1;
					filters.push(`eq=brightness=${b}:contrast=${c}:saturation=${s}`);
				}
				if (args.grayscale) filters.push("format=gray");
				if (args.sepia) filters.push("colorchannelmixer=.393:.769:.189:0:.349:.686:.168:0:.272:.534:.131");
				if (args.blur !== void 0 && args.blur > 0) filters.push(`gblur=sigma=${args.blur}`);
				if (args.sharpen) filters.push("unsharp=5:5:1.0:5:5:0.0");
				if (args.textOverlay) {
					const safeTxt = String(args.textOverlay).replace(/[\\':]/g, "\\$&");
					const [tx, ty] = String(args.textPos || "24:24").split(":");
					filters.push(`drawtext=text='${safeTxt}':fontcolor=white:fontsize=28:box=1:boxcolor=black@0.45:x=${tx || 24}:y=${ty || 24}`);
				}
				const ffArgs = ["-y", "-i", inPath];
				if (filters.length) ffArgs.push("-vf", filters.join(","));
				ffArgs.push("-frames:v", "1");
				const lower = outPath.toLowerCase();
				const q = Math.max(1, Math.min(100, args.quality ?? 92));
				if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
					ffArgs.push("-q:v", String(Math.max(1, Math.min(31, Math.round(31 - (q / 100) * 29)))));
				} else if (lower.endsWith(".webp") || lower.endsWith(".avif")) {
					ffArgs.push("-quality", String(q));
				}
				ffArgs.push(outPath);
				const res = await runBinary("ffmpeg", ffArgs, { cwd, timeoutMs: config.timeoutMs, signal: exec.signal });
				return suiteResult(res.ok && existsSync(outPath), `photo_edit -> ${basename(outPath)}`, {
					outputFile: outPath,
					bytes: existsSync(outPath) ? statSync(outPath).size : 0,
					filters,
					stderr: trimText(res.stderr, 4000)
				});
			},
			presentCall: (args) => ({ card: "generic", title: `Photo Edit -> ${basename(args.outputFile)}`, kind: "execute" })
		})
	);

	ctx.tools.register(
		defineTool({
			name: "video_sandbox",
			description: "Inspect, promote renders to active workspace, or clear the isolated NLE Video Sandbox ($DSH_SANDBOX_ROOT/video).",
			parameters: {
				action: { type: "string", required: true, enum: ["list", "export", "clean"] },
				sandboxFile: { type: "string", description: "Relative filename in video sandbox to copy into active workspace." },
				destPath: { type: "string", description: "Destination filename/path in active workspace." }
			},
			output: outputSpec,
			async execute(args, exec) {
				const sb = ensureSandboxDir("video");
				if (args.action === "list") {
					const items = [];
					for (const sub of ["", "renders", "tmp"]) {
						const d = sub ? join(sb, sub) : sb;
						if (!existsSync(d)) continue;
						for (const name of readdirSync(d)) {
							const p = join(d, name);
							const st = statSync(p);
							if (st.isFile()) items.push({ path: sub ? `${sub}/${name}` : name, bytes: st.size });
						}
					}
					return suiteResult(true, `Video sandbox (${sb}) has ${items.length} file(s)`, { sandboxDir: sb, files: items });
				}
				if (args.action === "clean") {
					for (const sub of ["tmp", "renders"]) {
						const d = join(sb, sub);
						if (existsSync(d)) rmSync(d, { recursive: true, force: true });
					}
					ensureSandboxDir("video", "renders");
					return suiteResult(true, "Cleared temporary video sandbox renders");
				}
				const cwd = await resolveWorkspaceCwd(ctx, exec);
				const src = resolvePathIn(sb, args.sandboxFile);
				const dst = resolvePathIn(cwd, args.destPath || basename(src));
				copyFileSync(src, dst);
				return suiteResult(true, `Exported ${basename(src)} -> ${dst}`, { src, dst, bytes: statSync(dst).size });
			},
			presentCall: (args) => ({ card: "generic", title: `Video Sandbox: ${args.action}`, kind: "other" })
		})
	);
}
