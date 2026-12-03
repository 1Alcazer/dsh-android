const std = @import("std");

// ==================== 1. ARM64 NEON SIMD Scanners & Hash ====================

export fn zig_simd_find_char(ptr: [*]const u8, len: usize, needle: u8) isize {
    if (len == 0) return -1;
    const Vec = @Vector(16, u8);
    const splat: Vec = @splat(needle);
    var i: usize = 0;
    while (i + 16 <= len) : (i += 16) {
        const chunk: Vec = ptr[i..][0..16].*;
        if (@reduce(.Or, chunk == splat)) {
            var j: usize = 0;
            while (j < 16) : (j += 1) {
                if (ptr[i + j] == needle) return @intCast(i + j);
            }
        }
    }
    while (i < len) : (i += 1) {
        if (ptr[i] == needle) return @intCast(i);
    }
    return -1;
}

export fn zig_simd_find_crlfcrlf(ptr: [*]const u8, len: usize) isize {
    if (len < 4) return -1;
    const Vec = @Vector(16, u8);
    const cr_splat: Vec = @splat('\r');
    var i: usize = 0;
    while (i + 16 <= len) : (i += 16) {
        const chunk: Vec = ptr[i..][0..16].*;
        if (@reduce(.Or, chunk == cr_splat)) {
            var j: usize = 0;
            while (j < 16 and i + j + 3 < len) : (j += 1) {
                const k = i + j;
                if (ptr[k] == '\r' and ptr[k + 1] == '\n' and ptr[k + 2] == '\r' and ptr[k + 3] == '\n') {
                    return @intCast(k);
                }
            }
        }
    }
    while (i + 3 < len) : (i += 1) {
        if (ptr[i] == '\r' and ptr[i + 1] == '\n' and ptr[i + 2] == '\r' and ptr[i + 3] == '\n') {
            return @intCast(i);
        }
    }
    return -1;
}

export fn zig_simd_count_lines(ptr: [*]const u8, len: usize) usize {
    if (len == 0) return 0;
    const Vec = @Vector(16, u8);
    const nl: Vec = @splat('\n');
    const zeros: Vec = @splat(0);
    const ones: Vec = @splat(1);
    var total: usize = 0;
    var i: usize = 0;
    while (i + 16 <= len) : (i += 16) {
        const chunk: Vec = ptr[i..][0..16].*;
        const mask = chunk == nl;
        const inc = @select(u8, mask, ones, zeros);
        total += @reduce(.Add, @as(@Vector(16, u16), inc));
    }
    while (i < len) : (i += 1) {
        if (ptr[i] == '\n') total += 1;
    }
    return total;
}

export fn zig_fnv1a64(ptr: [*]const u8, len: usize) u64 {
    var h: u64 = 0xcbf29ce484222325;
    var i: usize = 0;
    while (i < len) : (i += 1) {
        h ^= ptr[i];
        h *%= 0x100000001b3;
    }
    return h;
}

export fn zig_sha256(ptr: [*]const u8, len: usize, out32: *[32]u8) void {
    std.crypto.hash.sha2.Sha256.hash(ptr[0..len], out32, .{});
}

// ==================== 2. Trace-to-WASM JIT Binary Compiler & Stack VM ====================
// Emits spec-compliant WebAssembly 1.0 MVP binaries (\0asm v1) from distilled agent traces,
// and executes them deterministically with fuel bounds and DeoptGuard trap reporting.

const StepCallback = *const fn (?*anyopaque, [*]const u8, u32, [*]const u8, u32) callconv(.c) i32;
const AssertCallback = *const fn (?*anyopaque, i32, i32, [*]const u8, u32) callconv(.c) i32;
const BindCallback = *const fn (?*anyopaque, [*]const u8, u32, i32) callconv(.c) i32;

const ByteBuf = struct {
    buf: [*]u8,
    cap: usize,
    len: usize = 0,

    fn push(self: *ByteBuf, b: u8) bool {
        if (self.len >= self.cap) return false;
        self.buf[self.len] = b;
        self.len += 1;
        return true;
    }

    fn pushSlice(self: *ByteBuf, s: []const u8) bool {
        if (self.len + s.len > self.cap) return false;
        @memcpy(self.buf[self.len..][0..s.len], s);
        self.len += s.len;
        return true;
    }

    fn pushUleb(self: *ByteBuf, val_in: u32) bool {
        var v = val_in;
        while (true) {
            const byte: u8 = @intCast(v & 0x7f);
            v >>= 7;
            if (v == 0) {
                if (!self.push(byte)) return false;
                break;
            } else {
                if (!self.push(byte | 0x80)) return false;
            }
        }
        return true;
    }

    fn pushSleb(self: *ByteBuf, val_in: i32) bool {
        var v = val_in;
        while (true) {
            const byte: u8 = @intCast(@as(u32, @bitCast(v)) & 0x7f);
            v >>= 7;
            const sign_bit = (byte & 0x40) != 0;
            const done = (v == 0 and !sign_bit) or (v == -1 and sign_bit);
            if (done) {
                if (!self.push(byte)) return false;
                break;
            } else {
                if (!self.push(byte | 0x80)) return false;
            }
        }
        return true;
    }

    fn pushStr(self: *ByteBuf, s: []const u8) bool {
        return self.pushUleb(@intCast(s.len)) and self.pushSlice(s);
    }

    fn pushSection(self: *ByteBuf, sec_id: u8, payload: []const u8) bool {
        return self.push(sec_id) and self.pushUleb(@intCast(payload.len)) and self.pushSlice(payload);
    }
};

const StepMeta = struct {
    tool_off: u32,
    tool_len: u32,
    arg_off: u32,
    arg_len: u32,
    assert_mode: i32,
    pat_off: u32,
    pat_len: u32,
    bind_off: u32,
    bind_len: u32,
};

export fn zig_wasm_compile(
    ir_ptr: [*]const u8,
    ir_len: usize,
    out_wasm: [*]u8,
    out_cap: usize,
) i32 {
    const ir = ir_ptr[0..ir_len];
    var steps: [64]StepMeta = undefined;
    var step_count: usize = 0;

    // Linear memory data payload starts at offset 1024 inside page 0 (64 KiB max)
    var data_mem: [48 * 1024]u8 = undefined;
    var data_len: u32 = 0;
    const base_addr: u32 = 1024;

    var line_it = std.mem.splitScalar(u8, ir, '\n');
    while (line_it.next()) |raw_line| {
        const line = std.mem.trim(u8, raw_line, " \r\t");
        if (line.len == 0 or line[0] == '#') continue;
        if (step_count >= 64) return -2;

        // Parse 5 tab-separated fields: tool \t args \t assert_mode \t assert_pat \t bind_var
        var col_it = std.mem.splitScalar(u8, line, '\t');
        const tool = col_it.next() orelse continue;
        const args = col_it.next() orelse "{}";
        const amode_str = col_it.next() orelse "0";
        const pat = col_it.next() orelse "";
        const bind = col_it.next() orelse "";
        const amode = std.fmt.parseInt(i32, amode_str, 10) catch 0;

        const need = tool.len + args.len + pat.len + bind.len + 4;
        if (data_len + need > data_mem.len) return -3;

        const tool_off = base_addr + data_len;
        @memcpy(data_mem[data_len..][0..tool.len], tool);
        data_len += @intCast(tool.len);
        data_mem[data_len] = 0;
        data_len += 1;

        const arg_off = base_addr + data_len;
        @memcpy(data_mem[data_len..][0..args.len], args);
        data_len += @intCast(args.len);
        data_mem[data_len] = 0;
        data_len += 1;

        const pat_off = base_addr + data_len;
        @memcpy(data_mem[data_len..][0..pat.len], pat);
        data_len += @intCast(pat.len);
        data_mem[data_len] = 0;
        data_len += 1;

        const bind_off = base_addr + data_len;
        @memcpy(data_mem[data_len..][0..bind.len], bind);
        data_len += @intCast(bind.len);
        data_mem[data_len] = 0;
        data_len += 1;

        steps[step_count] = .{
            .tool_off = tool_off,
            .tool_len = @intCast(tool.len),
            .arg_off = arg_off,
            .arg_len = @intCast(args.len),
            .assert_mode = amode,
            .pat_off = pat_off,
            .pat_len = @intCast(pat.len),
            .bind_off = bind_off,
            .bind_len = @intCast(bind.len),
        };
        step_count += 1;
    }

    var out = ByteBuf{ .buf = out_wasm, .cap = out_cap };
    // WASM Magic + Version 1
    if (!out.pushSlice(&[_]u8{ 0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00 })) return -1;

    // Temporary section staging buffer
    var sec_mem: [16 * 1024]u8 = undefined;

    // 1. Type Section (id=1): 4 signatures
    {
        var s = ByteBuf{ .buf = &sec_mem, .cap = sec_mem.len };
        _ = s.pushUleb(4);
        // type 0: dsh_step(i32, i32, i32, i32) -> i32
        _ = s.pushSlice(&[_]u8{ 0x60, 0x04, 0x7f, 0x7f, 0x7f, 0x7f, 0x01, 0x7f });
        // type 1: dsh_assert(i32, i32, i32, i32) -> i32
        _ = s.pushSlice(&[_]u8{ 0x60, 0x04, 0x7f, 0x7f, 0x7f, 0x7f, 0x01, 0x7f });
        // type 2: dsh_bind(i32, i32, i32) -> i32
        _ = s.pushSlice(&[_]u8{ 0x60, 0x03, 0x7f, 0x7f, 0x7f, 0x01, 0x7f });
        // type 3: run_routine() -> i32
        _ = s.pushSlice(&[_]u8{ 0x60, 0x00, 0x01, 0x7f });
        if (!out.pushSection(1, sec_mem[0..s.len])) return -1;
    }

    // 2. Import Section (id=2): 3 host functions under "env"
    {
        var s = ByteBuf{ .buf = &sec_mem, .cap = sec_mem.len };
        _ = s.pushUleb(3);
        _ = s.pushStr("env") and s.pushStr("dsh_step") and s.push(0x00) and s.pushUleb(0);
        _ = s.pushStr("env") and s.pushStr("dsh_assert") and s.push(0x00) and s.pushUleb(1);
        _ = s.pushStr("env") and s.pushStr("dsh_bind") and s.push(0x00) and s.pushUleb(2);
        if (!out.pushSection(2, sec_mem[0..s.len])) return -1;
    }

    // 3. Function Section (id=3): 1 defined function (func index 3) of type 3
    {
        const fn_sec = [_]u8{ 0x01, 0x03 };
        if (!out.pushSection(3, &fn_sec)) return -1;
    }

    // 5. Memory Section (id=5): 1 linear memory with min=1 page (64 KiB)
    {
        const mem_sec = [_]u8{ 0x01, 0x00, 0x01 };
        if (!out.pushSection(5, &mem_sec)) return -1;
    }

    // 7. Export Section (id=7): "memory" (mem 0) + "run_routine" (func 3)
    {
        var s = ByteBuf{ .buf = &sec_mem, .cap = sec_mem.len };
        _ = s.pushUleb(2);
        _ = s.pushStr("memory") and s.push(0x02) and s.pushUleb(0);
        _ = s.pushStr("run_routine") and s.push(0x00) and s.pushUleb(3);
        if (!out.pushSection(7, sec_mem[0..s.len])) return -1;
    }

    // 10. Code Section (id=10): Body for func 3 (`run_routine`)
    {
        var body_mem: [12 * 1024]u8 = undefined;
        var b = ByteBuf{ .buf = &body_mem, .cap = body_mem.len };
        // 1 local declaration: 1 x i32 ($rc, index 0)
        _ = b.pushUleb(1) and b.pushUleb(1) and b.push(0x7f);

        for (steps[0..step_count], 0..) |st, idx| {
            // Execute step: dsh_step(tool_off, tool_len, arg_off, arg_len)
            _ = b.push(0x41) and b.pushSleb(@intCast(st.tool_off));
            _ = b.push(0x41) and b.pushSleb(@intCast(st.tool_len));
            _ = b.push(0x41) and b.pushSleb(@intCast(st.arg_off));
            _ = b.push(0x41) and b.pushSleb(@intCast(st.arg_len));
            _ = b.push(0x10) and b.pushUleb(0); // call 0 (env.dsh_step)
            _ = b.push(0x21) and b.pushUleb(0); // local.set 0 ($rc)

            // Guard assertion: dsh_assert(step_idx, assert_mode, pat_off, pat_len)
            _ = b.push(0x41) and b.pushSleb(@intCast(idx));
            _ = b.push(0x41) and b.pushSleb(st.assert_mode);
            _ = b.push(0x41) and b.pushSleb(@intCast(st.pat_off));
            _ = b.push(0x41) and b.pushSleb(@intCast(st.pat_len));
            _ = b.push(0x10) and b.pushUleb(1); // call 1 (env.dsh_assert)
            _ = b.push(0x45); // i32.eqz
            _ = b.push(0x04) and b.push(0x40); // if void
            _ = b.push(0x41) and b.pushSleb(@intCast(1000 + idx)); // deopt tag = 1000 + step_idx
            _ = b.push(0x0F); // return
            _ = b.push(0x0B); // end if

            // Optional variable extraction binding: dsh_bind(bind_off, bind_len, idx)
            if (st.bind_len > 0) {
                _ = b.push(0x41) and b.pushSleb(@intCast(st.bind_off));
                _ = b.push(0x41) and b.pushSleb(@intCast(st.bind_len));
                _ = b.push(0x41) and b.pushSleb(@intCast(idx));
                _ = b.push(0x10) and b.pushUleb(2); // call 2 (env.dsh_bind)
                _ = b.push(0x1A); // drop
            }
        }

        _ = b.push(0x41) and b.pushSleb(0); // i32.const 0 (routine succeeded!)
        _ = b.push(0x0B); // end function

        var s = ByteBuf{ .buf = &sec_mem, .cap = sec_mem.len };
        _ = s.pushUleb(1); // 1 function body
        _ = s.pushUleb(@intCast(b.len)) and s.pushSlice(body_mem[0..b.len]);
        if (!out.pushSection(10, sec_mem[0..s.len])) return -1;
    }

    // 11. Data Section (id=11): Active segment in mem 0 at offset 1024
    {
        var dsec_buf: [50 * 1024]u8 = undefined;
        var s = ByteBuf{ .buf = &dsec_buf, .cap = dsec_buf.len };
        _ = s.pushUleb(1); // 1 data segment
        _ = s.push(0x00); // active memidx 0
        _ = s.push(0x41) and s.pushSleb(1024) and s.push(0x0B); // offset expr: i32.const 1024; end
        _ = s.pushUleb(data_len) and s.pushSlice(data_mem[0..data_len]);
        if (!out.pushSection(11, dsec_buf[0..s.len])) return -1;
    }

    return @intCast(out.len);
}

fn readUleb(bytes: []const u8, pos: *usize) ?u32 {
    var result: u32 = 0;
    var shift: u5 = 0;
    while (pos.* < bytes.len) {
        const b = bytes[pos.*];
        pos.* += 1;
        result |= @as(u32, b & 0x7f) << shift;
        if ((b & 0x80) == 0) return result;
        if (shift >= 28) return null;
        shift += 7;
    }
    return null;
}

fn readSleb(bytes: []const u8, pos: *usize) ?i32 {
    var result: i32 = 0;
    var shift: u5 = 0;
    var b: u8 = 0;
    while (pos.* < bytes.len) {
        b = bytes[pos.*];
        pos.* += 1;
        result |= @as(i32, b & 0x7f) << shift;
        shift +%= 7;
        if ((b & 0x80) == 0) {
            if (shift < 32 and (b & 0x40) != 0) {
                result |= @as(i32, -1) << shift;
            }
            return result;
        }
        if (shift == 0) return null;
    }
    return null;
}

export fn zig_wasm_exec(
    wasm_ptr: [*]const u8,
    wasm_len: usize,
    user_ctx: ?*anyopaque,
    step_cb: StepCallback,
    assert_cb: AssertCallback,
    bind_cb: BindCallback,
    out_insns: ?*u32,
    out_fail_pc: ?*u32,
) i32 {
    const wasm = wasm_ptr[0..wasm_len];
    if (wasm.len < 8 or !std.mem.eql(u8, wasm[0..8], &[_]u8{ 0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00 })) {
        return -10;
    }

    var memory: [65536]u8 = @splat(0);
    var code_slice: []const u8 = &[_]u8{};

    // Walk sections
    var pos: usize = 8;
    while (pos < wasm.len) {
        const sec_id = wasm[pos];
        pos += 1;
        const sec_len = readUleb(wasm, &pos) orelse return -11;
        if (pos + sec_len > wasm.len) return -12;
        const sec = wasm[pos .. pos + sec_len];
        pos += sec_len;

        if (sec_id == 10) {
            // Code section: grab first defined body
            var cp: usize = 0;
            const fn_count = readUleb(sec, &cp) orelse return -13;
            if (fn_count >= 1) {
                const body_len = readUleb(sec, &cp) orelse return -14;
                if (cp + body_len > sec.len) return -15;
                code_slice = sec[cp .. cp + body_len];
            }
        } else if (sec_id == 11) {
            // Data section: load active segments into linear memory
            var dp: usize = 0;
            const seg_count = readUleb(sec, &dp) orelse return -16;
            var si: u32 = 0;
            while (si < seg_count) : (si += 1) {
                const flags = readUleb(sec, &dp) orelse return -17;
                if (flags != 0) return -18;
                if (dp >= sec.len or sec[dp] != 0x41) return -19;
                dp += 1;
                const offset = readSleb(sec, &dp) orelse return -20;
                if (dp >= sec.len or sec[dp] != 0x0b) return -21;
                dp += 1;
                const dlen = readUleb(sec, &dp) orelse return -22;
                if (offset < 0 or @as(usize, @intCast(offset)) + dlen > memory.len or dp + dlen > sec.len) return -23;
                @memcpy(memory[@intCast(offset)..][0..dlen], sec[dp .. dp + dlen]);
                dp += dlen;
            }
        }
    }

    if (code_slice.len == 0) return -24;

    // Decode locals in body header
    var pc: usize = 0;
    const local_decls = readUleb(code_slice, &pc) orelse return -25;
    var locals: [32]i32 = @splat(0);
    var l_idx: u32 = 0;
    var ld: u32 = 0;
    while (ld < local_decls) : (ld += 1) {
        const cnt = readUleb(code_slice, &pc) orelse return -26;
        if (pc >= code_slice.len) return -27;
        pc += 1; // type
        l_idx += cnt;
    }

    // Execute WebAssembly bytecode on stack VM with fuel limit
    var stack: [64]i32 = undefined;
    var sp: usize = 0;
    var depth: usize = 0;
    var insns: u32 = 0;
    const max_fuel: u32 = 100_000;

    while (pc < code_slice.len) {
        insns += 1;
        if (insns > max_fuel) return -30;
        const op = code_slice[pc];
        pc += 1;

        switch (op) {
            0x01 => {}, // nop
            0x04 => { // if blocktype
                if (pc >= code_slice.len) return -31;
                pc += 1; // blocktype
                if (sp == 0) return -32;
                sp -= 1;
                const cond = stack[sp];
                if (cond == 0) {
                    // Skip forward to matching else/end
                    var skip_depth: usize = 1;
                    while (pc < code_slice.len and skip_depth > 0) {
                        const skip_op = code_slice[pc];
                        pc += 1;
                        switch (skip_op) {
                            0x04 => {
                                if (pc < code_slice.len) pc += 1;
                                skip_depth += 1;
                            },
                            0x05 => {
                                if (skip_depth == 1) break;
                            },
                            0x0b => skip_depth -= 1,
                            0x41 => _ = readSleb(code_slice, &pc) orelse return -33,
                            0x20, 0x21, 0x22, 0x10, 0x0c => _ = readUleb(code_slice, &pc) orelse return -34,
                            else => {},
                        }
                    }
                } else {
                    depth += 1;
                }
            },
            0x05 => { // else
                var skip_depth: usize = 1;
                while (pc < code_slice.len and skip_depth > 0) {
                    const skip_op = code_slice[pc];
                    pc += 1;
                    switch (skip_op) {
                        0x04 => {
                            if (pc < code_slice.len) pc += 1;
                            skip_depth += 1;
                        },
                        0x0b => skip_depth -= 1,
                        0x41 => _ = readSleb(code_slice, &pc) orelse return -35,
                        0x20, 0x21, 0x22, 0x10, 0x0c => _ = readUleb(code_slice, &pc) orelse return -36,
                        else => {},
                    }
                }
            },
            0x0b => { // end
                if (depth == 0) break;
                depth -= 1;
            },
            0x0f => { // return
                if (out_insns) |p| p.* = insns;
                const ret = if (sp > 0) stack[sp - 1] else 0;
                if (ret >= 1000) {
                    if (out_fail_pc) |fp| fp.* = @intCast(pc);
                }
                return ret;
            },
            0x10 => { // call func_idx
                const fidx = readUleb(code_slice, &pc) orelse return -37;
                switch (fidx) {
                    0 => { // dsh_step(tool_ptr, tool_len, arg_ptr, arg_len)
                        if (sp < 4) return -38;
                        const alen: u32 = @bitCast(stack[sp - 1]);
                        const aptr: u32 = @bitCast(stack[sp - 2]);
                        const tlen: u32 = @bitCast(stack[sp - 3]);
                        const tptr: u32 = @bitCast(stack[sp - 4]);
                        sp -= 4;
                        if (aptr + alen > memory.len or tptr + tlen > memory.len) return -39;
                        const res = step_cb(user_ctx, (&memory).ptr + tptr, tlen, (&memory).ptr + aptr, alen);
                        stack[sp] = res;
                        sp += 1;
                    },
                    1 => { // dsh_assert(step_idx, mode, pat_ptr, pat_len)
                        if (sp < 4) return -40;
                        const plen: u32 = @bitCast(stack[sp - 1]);
                        const pptr: u32 = @bitCast(stack[sp - 2]);
                        const mode = stack[sp - 3];
                        const sidx = stack[sp - 4];
                        sp -= 4;
                        if (pptr + plen > memory.len) return -41;
                        const res = assert_cb(user_ctx, sidx, mode, (&memory).ptr + pptr, plen);
                        stack[sp] = res;
                        sp += 1;
                    },
                    2 => { // dsh_bind(var_ptr, var_len, mode)
                        if (sp < 3) return -42;
                        const mode = stack[sp - 1];
                        const vlen: u32 = @bitCast(stack[sp - 2]);
                        const vptr: u32 = @bitCast(stack[sp - 3]);
                        sp -= 3;
                        if (vptr + vlen > memory.len) return -43;
                        const res = bind_cb(user_ctx, (&memory).ptr + vptr, vlen, mode);
                        stack[sp] = res;
                        sp += 1;
                    },
                    else => return -44,
                }
            },
            0x1a => { // drop
                if (sp == 0) return -45;
                sp -= 1;
            },
            0x20 => { // local.get
                const idx = readUleb(code_slice, &pc) orelse return -46;
                if (idx >= 32 or sp >= 64) return -47;
                stack[sp] = locals[idx];
                sp += 1;
            },
            0x21 => { // local.set
                const idx = readUleb(code_slice, &pc) orelse return -48;
                if (idx >= 32 or sp == 0) return -49;
                sp -= 1;
                locals[idx] = stack[sp];
            },
            0x22 => { // local.tee
                const idx = readUleb(code_slice, &pc) orelse return -50;
                if (idx >= 32 or sp == 0) return -51;
                locals[idx] = stack[sp - 1];
            },
            0x41 => { // i32.const
                const v = readSleb(code_slice, &pc) orelse return -52;
                if (sp >= 64) return -53;
                stack[sp] = v;
                sp += 1;
            },
            0x45 => { // i32.eqz
                if (sp == 0) return -54;
                stack[sp - 1] = if (stack[sp - 1] == 0) 1 else 0;
            },
            0x46 => { // i32.eq
                if (sp < 2) return -55;
                stack[sp - 2] = if (stack[sp - 2] == stack[sp - 1]) 1 else 0;
                sp -= 1;
            },
            0x47 => { // i32.ne
                if (sp < 2) return -56;
                stack[sp - 2] = if (stack[sp - 2] != stack[sp - 1]) 1 else 0;
                sp -= 1;
            },
            0x6a => { // i32.add
                if (sp < 2) return -57;
                stack[sp - 2] +%= stack[sp - 1];
                sp -= 1;
            },
            0x6b => { // i32.sub
                if (sp < 2) return -58;
                stack[sp - 2] -%= stack[sp - 1];
                sp -= 1;
            },
            else => return -59,
        }
    }

    if (out_insns) |p| p.* = insns;
    return if (sp > 0) stack[sp - 1] else 0;
}
