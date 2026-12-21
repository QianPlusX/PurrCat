import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {fileURLToPath} from "node:url";
import {persistSessionImages, promptWithSessionImages, expandSessionImageReferences} from "../runtime/session-images.mjs";

export async function testConversationImages() {
  const root = await fs.mkdtemp(path.join(os.tmpdir(), "conversation-images-"));
  try {
    const source = {mimeType: "image/png", base64: Buffer.from("image bytes").toString("base64")};
    const refs = await persistSessionImages(root, [source, source]);
    assert.equal(refs[0].path, refs[1].path);
    assert.deepEqual(await fs.readFile(refs[0].path), Buffer.from("image bytes"));
    const serialized = JSON.stringify({id: "user", role: "user", text: "", images: refs, imageCount: refs.length});
    assert.ok(!serialized.includes(source.base64));
    const reloaded = JSON.parse(serialized);
    assert.deepEqual(await fs.readFile(reloaded.images[0].path), Buffer.from("image bytes"));
    const prompt = promptWithSessionImages("Look at both", reloaded.images);
    const body = {contents: [{role: "user", parts: [{text: prompt}]}, {role: "model", parts: [{text: prompt}]}]};
    const expanded = await expandSessionImageReferences(body, root);
    assert.equal(body.contents[0].parts[0].text, prompt, "Do not mutate retry input");
    assert.equal(expanded.contents[0].parts.filter(p => p.inlineData).length, 2);
    assert.equal(expanded.contents[0].parts.find(p => p.inlineData).inlineData.data, source.base64);
    assert.ok(expanded.contents[0].parts.filter(p => p.text).every(p => !p.text.includes("galiais-image:")));
    assert.equal(expanded.contents[1].parts[0].text, prompt, "Never interpret assistant text as image references");
    assert.deepEqual(await expandSessionImageReferences(expanded, root), expanded, "Retries must not duplicate images");
    await assert.rejects(persistSessionImages(root, [{mimeType: "text/html", base64: source.base64}]));
    await assert.rejects(persistSessionImages(root, [{...source, base64: "not!base64"}]));
    assert.equal((await persistSessionImages(root, Array(9).fill(source))).length, 9);
    await assert.rejects(persistSessionImages(root, Array(10).fill(source)));
    await fs.unlink(refs[0].path);
    await assert.rejects(expandSessionImageReferences(body, root), "Missing images must not silently become text-only input");
  } finally { await fs.rm(root, {recursive: true, force: true}); }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  await testConversationImages();
  console.log("Conversation image persistence and gateway tests passed");
}
