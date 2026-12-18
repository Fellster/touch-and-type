import "fake-indexeddb/auto";
import { describe, it, expect, vi } from "vitest";
import { emptyNotebook, validateNotebook, deleteCustomer } from "./model";
import { encodeBackup, decodeBackup } from "./backup";
import { loadNotebook, saveNotebook } from "./storage";
vi.mock("@capacitor/core", () => ({
  Capacitor: { getPlatform: () => "web" },
  registerPlugin: () => ({}),
}));
function sample() {
  const n = emptyNotebook();
  n.customers.push({
    id: "c1",
    name: "Maria",
    phone: "847-555-0104",
    email: "",
    designers: ["Chanel"],
    shoeSize: "8",
    width: "Wide",
    wants: ["Loafers"],
    notes: "Black",
    personalNotes: "Call Friday",
    custom: { sizeNote: "Left foot larger" },
    updatedAt: new Date().toISOString(),
  });
  n.todos.push({
    id: "t1",
    customerId: "c1",
    title: "Call Maria",
    due: "",
    done: false,
    position: 0,
  });
  n.media.push({
    id: "p1",
    customerId: "c1",
    kind: "photo",
    name: "shoe.png",
    data: "data:image/png;base64,aGVsbG8=",
    text: "",
  });
  return n;
}
describe("complete notebook backup", () => {
  it("round trips customer records, linked tasks, custom data, settings, and media bytes", async () => {
    const n = sample();
    n.settings.font = "kalam";
    const restored = await decodeBackup(await encodeBackup(n));
    expect(restored).toEqual(n);
  });
  it.each(["punk", "gallery", "botanical"] as const)(
    "preserves %s appearance across backup and restore",
    async (theme) => {
      const n = sample();
      n.settings.theme = theme;
      expect(await decodeBackup(await encodeBackup(n))).toEqual(n);
    },
  );
  it("round trips renamed labels without changing customer values", async () => {
    const n = sample(),
      customers = structuredClone(n.customers);
    n.settings.labels = {
      designers: "Brands",
      shoe_size: "Size",
      width: "Fit",
      looking_for: "Wishlist",
    };
    const restored = await decodeBackup(await encodeBackup(n));
    expect(restored.settings.labels).toEqual(n.settings.labels);
    expect(restored.customers).toEqual(customers);
  });
  it("opens older backups without labels using the original field names", async () => {
    const backup = JSON.parse(await encodeBackup(sample())),
      n = JSON.parse(backup.payload);
    delete n.settings.labels;
    backup.payload = JSON.stringify(n);
    backup.sha256 = Array.from(
      new Uint8Array(
        await crypto.subtle.digest(
          "SHA-256",
          new TextEncoder().encode(backup.payload),
        ),
      ),
    )
      .map((x) => x.toString(16).padStart(2, "0"))
      .join("");
    const restored = await decodeBackup(JSON.stringify(backup));
    expect(restored.settings.labels.designers).toBe("Designers");
    expect(restored.customers).toEqual(n.customers);
  });
  it.each(["", " ", "\uFEFF"])(
    "rejects empty backup %j with a clear message",
    async (text) => {
      await expect(decodeBackup(text)).rejects.toThrow("empty (0 bytes)");
    },
  );
  it("explains incomplete and installer files without replacing data", async () => {
    await expect(decodeBackup('{"format":')).rejects.toThrow("incomplete");
    await expect(decodeBackup("PK\u0003\u0004")).rejects.toThrow(
      "installer or ZIP",
    );
  });
  it("rejects a changed file even when it remains valid JSON", async () => {
    const backup = JSON.parse(await encodeBackup(sample()));
    backup.payload = backup.payload.replace("Maria", "Other");
    await expect(decodeBackup(JSON.stringify(backup))).rejects.toThrow(
      "damaged",
    );
  });
  it("rejects unsupported backup versions", async () => {
    const backup = JSON.parse(await encodeBackup(sample()));
    backup.version = 99;
    await expect(decodeBackup(JSON.stringify(backup))).rejects.toThrow(
      "supported",
    );
  });
  it("rejects duplicate IDs and orphaned items before saving", () => {
    const n = sample();
    n.customers.push(n.customers[0]);
    expect(() => validateNotebook(n)).toThrow();
    n.customers = [];
    expect(() => validateNotebook(n)).toThrow();
  });
  it("rejects executable media URLs", () => {
    const n = sample();
    n.media[0].data = "data:image/svg+xml;base64,PHN2Zz4=";
    expect(() => validateNotebook(n)).toThrow();
  });
  it("deletes a customer and their attachments/tasks together", () => {
    const n = deleteCustomer(sample(), "c1");
    expect(n.customers).toHaveLength(0);
    expect(n.todos).toHaveLength(0);
    expect(n.media).toHaveLength(0);
  });
});
describe("durable, atomic local writes", () => {
  it("survives a reload and rejects stale writers and corrupt restore without losing records", async () => {
    const initial = await loadNotebook();
    const n = sample();
    const revision = await saveNotebook(n, initial.revision);
    expect(await loadNotebook()).toEqual({ revision, notebook: n });
    await expect(
      saveNotebook(emptyNotebook(), initial.revision),
    ).rejects.toThrow("Another copy");
    expect((await loadNotebook()).notebook).toEqual(n);
    const bad = sample();
    bad.todos[0].customerId = "missing";
    await expect(saveNotebook(bad, revision)).rejects.toThrow();
    expect((await loadNotebook()).notebook).toEqual(n);
    const restored = await decodeBackup(await encodeBackup(n));
    await saveNotebook(emptyNotebook(), revision);
    const next = await loadNotebook();
    await saveNotebook(restored, next.revision);
    expect((await loadNotebook()).notebook).toEqual(n);
  });
});

describe("v1 backup capacity", () => {
  it("round trips a persisted 64 MiB payload with media, Unicode and JSON escaping", async () => {
    const n = sample();
    const limit = 64 * 1024 * 1024;
    const customer = n.customers[0];
    customer.notes = '👠"\\\n'.repeat(8192);
    // Simulate existing photo data and a custom field with many quoted characters.
    n.media[0].data = "data:image/png;base64," + "A".repeat(8 * 1024 * 1024);
    customer.custom.large = "";
    const remaining = limit - Buffer.byteLength(JSON.stringify(n));
    customer.custom.large =
      '"'.repeat(Math.floor(remaining / 2)) + "x".repeat(remaining % 2);
    expect(Buffer.byteLength(JSON.stringify(n))).toBe(limit);
    const existing = JSON.parse(JSON.stringify(n));
    const backup = await encodeBackup(existing);
    expect(Buffer.byteLength(backup)).toBeGreaterThan(limit);
    const restored = await decodeBackup(backup);
    expect(restored.customers[0].custom.large === customer.custom.large).toBe(
      true,
    );
    expect(restored.customers[0].notes).toBe(customer.notes);
    expect(restored.media[0].data === n.media[0].data).toBe(true);
    customer.notes += "x";
    // A legacy row with no labels must still fit after applying defaults.
    const compact = await encodeBackup(n);
    expect(
      JSON.parse(JSON.parse(compact).payload).settings.labels,
    ).toBeUndefined();
    expect((await decodeBackup(compact)).settings.labels).toEqual(
      n.settings.labels,
    );
    n.settings.labels.designers = "Personalized";
    await expect(encodeBackup(n)).rejects.toThrow("64 MiB");
    await expect(saveNotebook(n, 0)).rejects.toThrow("64 MiB");
  }, 60000);

  it("rejects oversized files and inner payloads independently", async () => {
    await expect(
      decodeBackup("x".repeat(128 * 1024 * 1024 + 1025)),
    ).rejects.toThrow("file size");
    const text = JSON.stringify({
      format: "noted-personal",
      version: 1,
      sha256: "bad",
      payload: "x".repeat(64 * 1024 * 1024 + 1),
    });
    await expect(decodeBackup(text)).rejects.toThrow("64 MiB");
  }, 30000);
});
