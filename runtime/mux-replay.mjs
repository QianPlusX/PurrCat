import fs from "node:fs";
import path from "node:path";
import {randomUUID} from "node:crypto";

// Delivery belongs to one live mux, never to its replacement. Spool detached output
// to a private unlinked file. Process death cannot leak a stale transcript into another turn.
export class MuxReplay {
  constructor(directory) {
    this.directory = directory;
    this.epoch = randomUUID();
    this.acked = this.sent = this.last = 0;
    this.entries = new Map();
    this.offset = 0;
    this.fd = null;
    this.window = 128;
  }

  get size() { return this.entries.size; }
  reconnect(window) {
    this.sent = this.acked;
    this.window = Number.isInteger(window) ? Math.max(1, Math.min(window, 4096)) : 4096;
    for (const entry of this.entries.values()) entry.replayed = true;
  }
  compact() {
    if (this.fd === null) return;
    if (!this.entries.size) { this.close(); return; }
    const file = path.join(this.directory, ".replay-" + randomUUID());
    const nextFd = fs.openSync(file, "wx+", 0o600);
    fs.unlinkSync(file);
    let nextOffset = 0;
    try {
      for (const entry of this.entries.values()) {
        if (entry.gap) continue;
        const buf = Buffer.allocUnsafe(entry.length);
        for (let at = 0; at < entry.length;) {
          const n = fs.readSync(this.fd, buf, at, entry.length - at, entry.offset + at);
          if (!n) throw new Error("short read during compact");
          at += n;
        }
        for (let at = 0; at < buf.length;) {
          const w = fs.writeSync(nextFd, buf, at, buf.length - at, nextOffset + at);
          if (!w) throw new Error("short write during compact");
          at += w;
        }
        entry.offset = nextOffset;
        nextOffset += buf.length;
      }
      fs.closeSync(this.fd);
      this.fd = nextFd;
      this.offset = nextOffset;
    } catch (err) {
      try { fs.closeSync(nextFd); } catch {}
      throw err;
    }
  }
  append(line, replayed = false) {
    const data = Buffer.from(line);
    if (this.entries.size >= 65536) return false;
    if (this.offset + data.length > 64 * 1024 * 1024 && this.fd !== null) {
      this.compact();
    }
    if (this.offset + data.length > 64 * 1024 * 1024) return false;
    if (this.fd === null) {
      const file = path.join(this.directory, ".replay-" + randomUUID());
      this.fd = fs.openSync(file, "wx+", 0o600);
      fs.unlinkSync(file);
    }
    for (let at = 0; at < data.length;) {
      const written = fs.writeSync(this.fd, data, at, data.length - at, this.offset + at);
      if (!written) throw new Error("short write");
      at += written;
    }
    this.entries.set(++this.last, {offset:this.offset, length:data.length, replayed:Boolean(replayed)});
    this.offset += data.length;
    return true;
  }
  markGap(channel) {
    // Keep one marker outside the spool so it survives both ENOSPC and a second disconnect.
    if (this.entries.get(this.last)?.gap) return;
    this.entries.set(++this.last, {gap:true, channel});
  }
  pump(send) {
    while (this.sent < this.last && this.sent - this.acked < this.window) {
      const seq = this.sent + 1;
      const {length,offset,gap,channel,replayed} = this.entries.get(seq);
      if (gap) {
        if (!send(JSON.stringify({galiaisDelivery:{epoch:this.epoch,seq},method:"galiais/replayGap",params:{channel}}))) break;
        this.sent = seq;
        continue;
      }
      const buf = Buffer.allocUnsafe(length);
      for (let at = 0; at < length;) {
        const n = fs.readSync(this.fd, buf, at, length - at, offset + at);
        if (!n) throw new Error("short read");
        at += n;
      }
      const packet = JSON.parse(buf.toString());
      delete packet.galiaisDelivery;
      delete packet.galiaisReplayed;
      const frame = replayed
        ? {galiaisDelivery:{epoch:this.epoch,seq},galiaisReplayed:true,...packet}
        : {galiaisDelivery:{epoch:this.epoch,seq},...packet};
      if (!send(JSON.stringify(frame))) break;
      this.sent = seq;
    }
  }
  ack(receipt) {
    if (receipt?.epoch !== this.epoch || !Number.isSafeInteger(receipt.seq) ||
        receipt.seq <= this.acked || receipt.seq > this.sent) return;
    while (this.acked < receipt.seq) this.entries.delete(++this.acked);
    if (!this.size) this.close();
  }
  close() {
    if (this.fd !== null) fs.closeSync(this.fd);
    this.fd = null;
    this.offset = 0;
  }
}

// Unknown reverse RPCs may have side effects. Only explicitly interactive or
// read-only requests are safe to deliver again when the old receiver disappears.
export function mayRedeliver(method) {
  return [
    "approval/ask", "galiais/userRequest", "agent/requestPermission", "agent/requestElicitation", "agent/requestUserInput", "computerUse/approveHighRisk",
    "item/commandExecution/requestApproval", "item/fileChange/requestApproval", "item/permissions/requestApproval",
    "item/tool/requestUserInput", "mcpServer/elicitation/request", "execCommandApproval", "applyPatchApproval",
    "selfBuild/hostStatus", "toolchains/aptStatus",
  ].includes(method);
}
