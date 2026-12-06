import { existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from "node:fs";
import { basename, dirname, extname, join } from "node:path";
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

export const name = "plugin-cad3d";
export const inject = ["tools"];
export const Config = z.object({
	timeoutMs: z.number().default(180000)
}).default({});

const PARAMETRIC_TEMPLATES = {
	enclosure: `// Parametric Electronics Enclosure\nw=80; d=55; h=28; wall=2.2; r=4;\ndifference() {\n  minkowski() { cube([w-2*r, d-2*r, h-1], center=true); cylinder(r=r, h=1, $fn=32); }\n  translate([0,0,wall]) minkowski() { cube([w-2*r-2*wall, d-2*r-2*wall, h], center=true); cylinder(r=max(1,r-wall), h=1, $fn=32); }\n  translate([w/2-1,0,0]) cube([6,14,8], center=true);\n}`,
	bracket: `// Parametric Structural L-Bracket\nthick=4; w=30; h=45; base=40; hole_r=2.6;\nunion() {\n  difference() { cube([base, w, thick]); translate([base-10, w/2, -1]) cylinder(r=hole_r, h=thick+2, $fn=24); }\n  difference() { cube([thick, w, h]); translate([-1, w/2, h-10]) rotate([0,90,0]) cylinder(r=hole_r, h=thick+2, $fn=24); }\n  linear_extrude(height=thick) polygon([[0,0],[22,0],[0,22]]);\n}`,
	gear: `use <MCAD/involute_gears.scad>\ngear(number_of_teeth=24, circular_pitch=260, gear_thickness=8, rim_thickness=8, hub_thickness=12, bore_diameter=5);`
};

function parseStlTriangles(filePath, maxTris = 25000) {
	const buf = readFileSync(filePath);
	const header = buf.slice(0, Math.min(256, buf.length)).toString("utf8");
	const tris = [];
	if (/^\s*solid\b/i.test(header) && buf.includes("facet normal")) {
		const text = buf.toString("utf8");
		const re = /vertex\s+([-+]?\d*\.?\d+(?:[eE][-+]?\d+)?)\s+([-+]?\d*\.?\d+(?:[eE][-+]?\d+)?)\s+([-+]?\d*\.?\d+(?:[eE][-+]?\d+)?)/g;
		let cur = [];
		let m;
		while ((m = re.exec(text)) !== null) {
			cur.push([Number(m[1]), Number(m[2]), Number(m[3])]);
			if (cur.length === 3) {
				tris.push(cur);
				cur = [];
				if (tris.length >= maxTris) break;
			}
		}
		return tris;
	}
	if (buf.length < 84) return tris;
	const count = buf.readUInt32LE(80);
	const limit = Math.min(count, maxTris);
	const step = count > maxTris ? Math.max(1, Math.floor(count / maxTris)) : 1;
	for (let i = 0; i < count && tris.length < limit; i += step) {
		const off = 84 + i * 50;
		if (off + 50 > buf.length) break;
		tris.push([
			[buf.readFloatLE(off + 12), buf.readFloatLE(off + 16), buf.readFloatLE(off + 20)],
			[buf.readFloatLE(off + 24), buf.readFloatLE(off + 28), buf.readFloatLE(off + 32)],
			[buf.readFloatLE(off + 36), buf.readFloatLE(off + 40), buf.readFloatLE(off + 44)]
		]);
	}
	return tris;
}

function renderOrthographicSvg(tris, width = 640, height = 480) {
	if (!tris.length) return "<svg xmlns=\"http://www.w3.org/2000/svg\"/>";
	// Project vertices isometrically cleanly
	const cosA = Math.cos(Math.PI / 4);
	const sinA = Math.sin(Math.PI / 4);
	const tilt = Math.PI / 5;
	const proj = ([x, y, z]) => {
		const rx = x * cosA - y * sinA;
		const ry0 = x * sinA + y * cosA;
		const ry = -(z * Math.cos(tilt) - ry0 * Math.sin(tilt));
		const depth = ry0 * Math.cos(tilt) + z * Math.sin(tilt);
		return [rx, ry, depth];
	};
	let minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity;
	const pTris = tris.map((t) => {
		const pts = t.map(proj);
		for (const [px, py] of pts) {
			if (px < minX) minX = px;
			if (px > maxX) maxX = px;
			if (py < minY) minY = py;
			if (py > maxY) maxY = py;
		}
		const depth = (pts[0][2] + pts[1][2] + pts[2][2]) / 3;
		const ax = t[1][0] - t[0][0], ay = t[1][1] - t[0][1], az = t[1][2] - t[0][2];
		const bx = t[2][0] - t[0][0], by = t[2][1] - t[0][1], bz = t[2][2] - t[0][2];
		const nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
		const nl = Math.hypot(nx, ny, nz) || 1;
		const light = Math.max(0.22, Math.min(0.95, 0.45 + 0.5 * ((nx * 0.4 + ny * -0.5 + nz * 0.75) / nl)));
		return { pts, depth, shade: Math.round(light * 230) };
	});
	pTris.sort((a, b) => a.depth - b.depth);
	const span = Math.max(maxX - minX, maxY - minY, 1e-4);
	const scale = Math.min(width - 48, height - 48) / span;
	const cx = (minX + maxX) / 2, cy = (minY + maxY) / 2;
	const polys = pTris
		.map(({ pts, shade }) => {
			const s = pts
				.map(([x, y]) => `${(width / 2 + (x - cx) * scale).toFixed(1)},${(height / 2 + (y - cy) * scale).toFixed(1)}`)
				.join(" ");
			return `<polygon points="${s}" fill="rgb(${Math.round(shade * 0.55)},${Math.round(shade * 0.72)},${shade})" stroke="rgba(15,17,21,0.18)" stroke-width="0.4"/>`;
		})
		.join("\n");
	return `<svg xmlns="http://www.w3.org/2000/svg" width="${width}" height="${height}" viewBox="0 0 ${width} ${height}" style="background:#0f1115">\n${polys}\n</svg>`;
}

function buildInteractiveCadHtml(title, tris, infoJson) {
	const flat = [];
	for (const t of tris.slice(0, 12000)) {
		flat.push(
			Number(t[0][0].toFixed(3)), Number(t[0][1].toFixed(3)), Number(t[0][2].toFixed(3)),
			Number(t[1][0].toFixed(3)), Number(t[1][1].toFixed(3)), Number(t[1][2].toFixed(3)),
			Number(t[2][0].toFixed(3)), Number(t[2][1].toFixed(3)), Number(t[2][2].toFixed(3))
		);
	}
	return `<!doctype html>
<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>${title} — DSH 3D CAD Studio</title>
<style>body{margin:0;background:#0f1115;color:#f3f4f6;font-family:system-ui,sans-serif;overflow:hidden}
#hud{position:fixed;top:12px;left:12px;background:rgba(15,17,21,.82);padding:10px 14px;border-radius:10px;border:1px solid #2b3240;font-size:12px;line-height:1.5}
canvas{display:block;width:100vw;height:100vh;touch-action:none}</style></head>
<body><canvas id="c"></canvas><div id="hud"><b>${title}</b><br><span id="meta"></span><br>Drag to orbit · Pinch/wheel to zoom</div>
<script>
const V=new Float32Array(${JSON.stringify(flat)});
const INFO=${JSON.stringify(infoJson || {})};
document.getElementById('meta').textContent=\`Faces: \${INFO.faces||V.length/9} · Size: \${(INFO.bbox?.size||[]).map(n=>n.toFixed(1)).join('×')} mm\`;
const c=document.getElementById('c'),g=c.getContext('2d');
let minX=1e9,maxX=-1e9,minY=1e9,maxY=-1e9,minZ=1e9,maxZ=-1e9;
for(let i=0;i<V.length;i+=3){minX=Math.min(minX,V[i]);maxX=Math.max(maxX,V[i]);minY=Math.min(minY,V[i+1]);maxY=Math.max(maxY,V[i+1]);minZ=Math.min(minZ,V[i+2]);maxZ=Math.max(maxZ,V[i+2]);}
const cx=(minX+maxX)/2,cy=(minY+maxY)/2,cz=(minZ+maxZ)/2,rad=Math.max(maxX-minX,maxY-minY,maxZ-minZ,1);
let yaw=0.7,pitch=0.5,zoom=1.0,drag=null;
function resize(){c.width=innerWidth*devicePixelRatio;c.height=innerHeight*devicePixelRatio;draw();}
addEventListener('resize',resize);
c.addEventListener('pointerdown',e=>{drag={x:e.clientX,y:e.clientY};c.setPointerCapture(e.pointerId);});
c.addEventListener('pointermove',e=>{if(!drag)return;yaw+=(e.clientX-drag.x)*0.01;pitch=Math.max(-1.5,Math.min(1.5,pitch+(e.clientY-drag.y)*0.01));drag={x:e.clientX,y:e.clientY};draw();});
c.addEventListener('pointerup',()=>drag=null);
c.addEventListener('wheel',e=>{zoom=Math.max(0.25,Math.min(5,zoom*(e.deltaY>0?0.9:1.1)));draw();},{passive:true});
function draw(){
  const W=c.width,H=c.height,S=Math.min(W,H)*0.62*zoom/rad;
  g.fillStyle='#0f1115';g.fillRect(0,0,W,H);
  const cyw=Math.cos(yaw),syw=Math.sin(yaw),cph=Math.cos(pitch),sph=Math.sin(pitch);
  const list=[];
  for(let i=0;i<V.length;i+=9){
    const pts=[];let zsum=0;
    for(let k=0;k<3;k++){
      const x=V[i+k*3]-cx,y=V[i+k*3+1]-cy,z=V[i+k*3+2]-cz;
      const x1=x*cyw-y*syw,y1=x*syw+y*cyw;
      const y2=y1*cph-z*sph,z2=y1*sph+z*cph;
      pts.push([W/2+x1*S,H/2-z2*S,x1,y2,z2]);zsum+=y2;
    }
    const ax=pts[1][2]-pts[0][2],ay=pts[1][3]-pts[0][3],az=pts[1][4]-pts[0][4];
    const bx=pts[2][2]-pts[0][2],by=pts[2][3]-pts[0][3],bz=pts[2][4]-pts[0][4];
    const ny=az*bx-ax*bz;if(ny>0)continue;
    const nl=Math.hypot(ay*bz-az*by,ny,ax*by-ay*bx)||1;
    const l=Math.max(0.2,Math.min(1,0.4+0.6*(-ny/nl)));
    list.push([zsum,pts,l]);
  }
  list.sort((a,b)=>b[0]-a[0]);
  for(const[,p,l]of list){
    const s=Math.round(l*235);
    g.fillStyle=\`rgb(\${Math.round(s*.45)},\${Math.round(s*.72)},\${s})\`;
    g.beginPath();g.moveTo(p[0][0],p[0][1]);g.lineTo(p[1][0],p[1][1]);g.lineTo(p[2][0],p[2][1]);g.closePath();g.fill();
  }
}
resize();
</script></body></html>`;
}

export async function apply(ctx, config) {
	const outputSpec = suiteOutputSpec();

	ctx.tools.register(
		defineTool({
			name: "cad_model",
			description: "Compile parametric OpenSCAD CSG scripts (with CGAL + MCAD library support) natively on ARM64 into 3D printable STL/OFF/AMF/3MF or 2D laser DXF/SVG, and automatically compute volume, surface area, and bounding dimensions.",
			parameters: {
				scadCode: { type: "string", description: "OpenSCAD script source (or omit if scadFile or template is given)." },
				scadFile: { type: "string", description: "Existing .scad file path to compile." },
				template: { type: "string", enum: ["enclosure", "bracket", "gear"], description: "Optional parametric CAD starter template." },
				outputFile: { type: "string", required: true, description: "Output geometry path (.stl, .off, .amf, .dxf, .svg, .csg)." },
				params: { type: "json", description: "Optional OpenSCAD -D parameter overrides map, e.g. { w: 100, h: 40 }." },
				sandbox: { type: "boolean", description: "Resolve output inside isolated CAD sandbox if relative path." }
			},
			output: outputSpec,
			async execute(args, exec) {
				const cwd = args.sandbox ? ensureSandboxDir("cad3d") : await resolveWorkspaceCwd(ctx, exec);
				const outPath = resolvePathIn(cwd, args.outputFile);
				mkdirSync(dirname(outPath), { recursive: true });
				let scadPath = args.scadFile ? resolvePathIn(cwd, args.scadFile) : "";
				const code = args.scadCode ?? (args.template ? PARAMETRIC_TEMPLATES[args.template] : undefined);
				if (!scadPath) {
					if (!code) throw new ToolArgsError(["Provide scadCode, scadFile, or template"]);
					scadPath = join(ensureSandboxDir("cad3d", "sources"), `${basename(outPath)}.scad`);
					writeFileSync(scadPath, code, "utf8");
				}
				const cliArgs = ["-o", outPath];
				if (args.params && typeof args.params === "object") {
					for (const [k, v] of Object.entries(args.params)) {
						cliArgs.push("-D", `${k}=${typeof v === "string" ? JSON.stringify(v) : String(v)}`);
					}
				}
				cliArgs.push(scadPath);
				const res = await runBinary("openscad", cliArgs, { cwd, timeoutMs: config.timeoutMs, signal: exec.signal });
				if (!res.ok || !existsSync(outPath)) {
					return suiteResult(false, `OpenSCAD compile failed (exit ${res.exitCode})`, {
						scadPath,
						stderr: trimText(res.stderr)
					});
				}
				let meshInfo = null;
				const ext = extname(outPath).toLowerCase();
				if ([".stl", ".off", ".obj", ".ply"].includes(ext)) {
					const infoRes = await runBinary("dsh-cad-convert", ["info", outPath], { signal: exec.signal });
					if (infoRes.ok) {
						try {
							meshInfo = JSON.parse(infoRes.stdout);
						} catch {
						}
					}
				}
				return suiteResult(true, `Compiled 3D CAD ${basename(outPath)} (${statSync(outPath).size} bytes)`, {
					scadPath,
					outputFile: outPath,
					bytes: statSync(outPath).size,
					meshInfo,
					compilerLog: trimText(res.stderr, 4000)
				});
			},
			presentCall: (args) => ({ card: "generic", title: `3D CAD Model -> ${args.outputFile}`, kind: "other" })
		})
	);

	ctx.tools.register(
		defineTool({
			name: "cad_convert",
			description: "Inspect 3D mesh topology/volume/bounds or transcode 3D CAD assets across GLB, GLTF, STL, OBJ, PLY, Collada (.dae), FBX, OFF, X3D via native Bionic Assimp engine.",
			parameters: {
				action: { type: "string", required: true, enum: ["info", "convert", "formats"] },
				inputFile: { type: "string", description: "Source 3D model path." },
				outputFile: { type: "string", description: "Target 3D model path (for convert)." },
				formatId: { type: "string", description: "Optional explicit Assimp export format ID (e.g. glb2, gltf2, stl, obj, ply, collada)." }
			},
			output: outputSpec,
			async execute(args, exec) {
				if (args.action === "formats") {
					const res = await runBinary("dsh-cad-convert", ["formats"], { signal: exec.signal });
					return suiteResult(res.ok, "Listed Assimp 3D CAD export formats", res.ok ? JSON.parse(res.stdout) : res.stderr);
				}
				const cwd = await resolveWorkspaceCwd(ctx, exec);
				if (!args.inputFile) throw new ToolArgsError(["inputFile is required"]);
				const inPath = resolvePathIn(cwd, args.inputFile);
				if (args.action === "info") {
					const res = await runBinary("dsh-cad-convert", ["info", inPath], { signal: exec.signal });
					return suiteResult(res.ok, `CAD info for ${basename(inPath)}`, res.ok ? JSON.parse(res.stdout) : res.stderr);
				}
				if (!args.outputFile) throw new ToolArgsError(["outputFile is required for convert"]);
				const outPath = resolvePathIn(cwd, args.outputFile);
				mkdirSync(dirname(outPath), { recursive: true });
				const cli = ["convert", inPath, outPath, ...(args.formatId ? [args.formatId] : [])];
				const res = await runBinary("dsh-cad-convert", cli, { cwd, timeoutMs: config.timeoutMs, signal: exec.signal });
				return suiteResult(res.ok, `Converted ${basename(inPath)} -> ${basename(outPath)}`, res.ok ? JSON.parse(res.stdout) : res.stderr);
			},
			presentCall: (args) => ({ card: "generic", title: `3D CAD ${args.action}`, kind: "other" })
		})
	);

	ctx.tools.register(
		defineTool({
			name: "cad_preview",
			description: "Generate both a shaded isometric SVG engineering preview AND a self-contained offline interactive 3D orbit HTML viewer from any STL/OBJ/GLB model.",
			parameters: {
				inputFile: { type: "string", required: true, description: "Input 3D CAD file (.stl, .glb, .obj, .ply, .off)." },
				outPrefix: { type: "string", description: "Output prefix path (creates <prefix>.svg and <prefix>.html)." }
			},
			output: outputSpec,
			async execute(args, exec) {
				const cwd = await resolveWorkspaceCwd(ctx, exec);
				const inPath = resolvePathIn(cwd, args.inputFile);
				let stlPath = inPath;
				if (extname(inPath).toLowerCase() !== ".stl") {
					stlPath = join(ensureSandboxDir("cad3d", "preview-tmp"), `${basename(inPath)}.stl`);
					const conv = await runBinary("dsh-cad-convert", ["convert", inPath, stlPath, "stl"], { signal: exec.signal });
					if (!conv.ok) return suiteResult(false, "Cannot convert mesh for preview", conv.stderr);
				}
				const infoRes = await runBinary("dsh-cad-convert", ["info", stlPath], { signal: exec.signal });
				const info = infoRes.ok ? JSON.parse(infoRes.stdout) : null;
				const tris = parseStlTriangles(stlPath);
				const baseOut = args.outPrefix
					? resolvePathIn(cwd, args.outPrefix)
					: join(ensureSandboxDir("cad3d", "previews"), basename(inPath, extname(inPath)));
				mkdirSync(dirname(baseOut), { recursive: true });
				const svgPath = `${baseOut}.svg`;
				const htmlPath = `${baseOut}.html`;
				writeFileSync(svgPath, renderOrthographicSvg(tris), "utf8");
				writeFileSync(htmlPath, buildInteractiveCadHtml(basename(inPath), tris, info), "utf8");
				return suiteResult(true, `Generated 3D CAD preview (${tris.length} faces rendered)`, {
					svgPath,
					htmlPath,
					meshInfo: info
				});
			},
			presentCall: (args) => ({ card: "generic", title: `3D Preview ${basename(args.inputFile)}`, kind: "other" })
		})
	);
}
