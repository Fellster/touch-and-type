import { beforeEach, describe, expect, it, vi } from "vitest";
const mocks = vi.hoisted(() => ({
  exportFile: vi.fn(),
  append: vi.fn(),
  readChunk: vi.fn(),
  closeRead: vi.fn(),
  importFile: vi.fn(),
  save: vi.fn(),
  load: vi.fn(),
}));
vi.mock("@capacitor/core", () => ({
  Capacitor: { getPlatform: () => "android" },
  registerPlugin: () => mocks,
}));
import {
  downloadBackup,
  importBackup,
  loadNotebook,
  saveNotebook,
} from "./storage";
beforeEach(() => mocks.exportFile.mockReset());
describe("native backup confirmation", () => {
  it.each([
    undefined,
    { bytes: 0, verified: true },
    { bytes: 100, verified: false },
  ])("rejects unverified export result %j", async (result) => {
    mocks.exportFile.mockResolvedValue(result);
    await expect(downloadBackup('{"format":"noted-personal"}')).rejects.toThrow(
      "not verified",
    );
  });
  it("accepts only a nonempty verified result and forwards the chosen location", async () => {
    mocks.exportFile.mockResolvedValue({ bytes: 27, verified: true });
    await downloadBackup('{"format":"noted-personal"}', "drive");
    expect(mocks.exportFile).toHaveBeenCalledWith(
      expect.objectContaining({
        destination: "drive",
        text: '{"format":"noted-personal"}',
      }),
    );
  });
});

it("chunks large backups without splitting surrogate pairs and requires the exact verified size", async () => {
  const text = "x".repeat(128 * 1024 - 1) + "👠é";
  const bytes = Buffer.byteLength(text);
  mocks.exportFile.mockResolvedValue({ bytes, verified: true });
  await downloadBackup(text);
  const chunks = mocks.append.mock.calls.map(([chunk]) => chunk);
  expect(chunks.map((chunk) => chunk.offset)).toEqual([0, 128 * 1024 - 1]);
  expect(chunks[1].text).toBe("👠é");
  expect(chunks[0].token).toBe(chunks[1].token);
  expect(mocks.exportFile).toHaveBeenCalledWith(
    expect.objectContaining({ token: chunks[0].token, bytes }),
  );
  mocks.exportFile.mockResolvedValue({ bytes: bytes - 1, verified: true });
  await expect(downloadBackup(text)).rejects.toThrow("not verified");
});

it("reads split UTF-8 strictly and closes interrupted imports", async () => {
  mocks.importFile.mockResolvedValue({ token: "file" });
  const bytes = Buffer.from("👠");
  mocks.readChunk
    .mockResolvedValueOnce({
      data: bytes.subarray(0, 1).toString("base64"),
      done: false,
    })
    .mockResolvedValueOnce({
      data: bytes.subarray(1).toString("base64"),
      done: true,
    });
  expect(await importBackup()).toBe("👠");
  mocks.readChunk.mockResolvedValueOnce({ data: "/w==", done: true });
  await expect(importBackup()).rejects.toThrow();
  expect(mocks.closeRead).toHaveBeenCalledTimes(2);
});

it("restores a chunked snapshot through one revision-checked commit", async () => {
  const { emptyNotebook } = await import("./model");
  const notebook = emptyNotebook();
  notebook.customFields = [{ value: "y".repeat(150000) }];
  const payload = JSON.stringify(notebook);
  mocks.load.mockResolvedValue({ revision: 9, token: "db" });
  mocks.readChunk.mockResolvedValueOnce({
    data: Buffer.from(payload).toString("base64"),
    done: true,
  });
  const snapshot = await loadNotebook();
  expect(snapshot.notebook).toEqual(notebook);
  mocks.append.mockClear();
  mocks.save.mockResolvedValue({ revision: 10 });
  expect(await saveNotebook(snapshot.notebook, snapshot.revision)).toBe(10);
  expect(
    JSON.parse(mocks.append.mock.calls.map(([chunk]) => chunk.text).join("")),
  ).toEqual(notebook);
  expect(mocks.save).toHaveBeenCalledWith({
    revision: 9,
    token: expect.any(String),
    bytes: Buffer.byteLength(payload),
  });
});
