const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_123";
const BOB_UID = "bob_456";

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

function validTrackPayload(uid, overrides = {}) {
  const now = new Date(Date.now() - 1000);
  return {
    userId: uid,
    title: "Midnight Groove",
    artist: "Studio Artist",
    album: "Sessions Vol 1",
    fileName: "midnight_groove.mp3",
    mimeType: "audio/mpeg",
    category: "Music",
    durationMs: 185000,
    sizeBytes: 102400,
    chunkCount: 0,
    storageMode: "METADATA_LOCAL_CACHE",
    favorite: false,
    createdAt: now,
    updatedAt: now,
    ...overrides,
  };
}

test("Unauthenticated user: cannot read or write tracks or chunks", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).collection("tracks").get());
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("tracks").doc("track_1").set(
      validTrackPayload(ALICE_UID)
    )
  );
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("tracks").doc("track_1")
      .collection("chunks").doc("chunk_000").get()
  );
});

function makeBlob(db, text) {
  return db.app.firebase.firestore.Blob.fromUint8Array(new Uint8Array(Buffer.from(text)));
}

test("Authenticated owner: valid Kotlin track create, chunk create, partial update, and delete succeed", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const trackRef = aliceDb.collection("users").doc(ALICE_UID).collection("tracks").doc("track_1");

  // 1. Create initial track doc (without @DocumentId `id` field)
  await assertSucceeds(trackRef.set(validTrackPayload(ALICE_UID)));

  // 2. Upload binary chunk doc under existing parent track
  const chunkRef = trackRef.collection("chunks").doc("chunk_000");
  await assertSucceeds(
    chunkRef.set({
      userId: ALICE_UID,
      trackId: "track_1",
      chunkIndex: 0,
      data: makeBlob(aliceDb, "fake-mp3-frame-bytes-for-test"),
      createdAt: new Date(Date.now() - 500),
    })
  );

  // 3. Partial update finalizing chunk upload & toggling favorite
  await assertSucceeds(
    trackRef.update({
      chunkCount: 1,
      storageMode: "CLOUD_CHUNKS",
      favorite: true,
      title: "Midnight Groove (Master)",
      updatedAt: new Date(Date.now() - 200),
    })
  );

  // 4. Owner list query succeeds (matches Kotlin AudioRepository)
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("tracks").get()
  );
  await assertSucceeds(
    trackRef.collection("chunks").orderBy("chunkIndex").get()
  );

  // 5. Owner delete chunk & track succeeds
  await assertSucceeds(chunkRef.delete());
  await assertSucceeds(trackRef.delete());
});

test("Security bounds: reject ghost fields, @DocumentId id, future timestamps, oversized strings, and immutable mutations", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const tracksCol = aliceDb.collection("users").doc(ALICE_UID).collection("tracks");

  // Reject @DocumentId `id` inside body
  await assertFails(
    tracksCol.doc("track_bad_id").set(validTrackPayload(ALICE_UID, { id: "track_bad_id" }))
  );

  // Reject ghost field
  await assertFails(
    tracksCol.doc("track_ghost").set(validTrackPayload(ALICE_UID, { isAdmin: true }))
  );

  // Reject future timestamp
  await assertFails(
    tracksCol.doc("track_future").set(
      validTrackPayload(ALICE_UID, { createdAt: new Date(Date.now() + 60000) })
    )
  );

  // Reject invalid category
  await assertFails(
    tracksCol.doc("track_cat").set(validTrackPayload(ALICE_UID, { category: "InvalidGenre" }))
  );

  // Reject oversized title (> 120)
  await assertFails(
    tracksCol.doc("track_long").set(validTrackPayload(ALICE_UID, { title: "A".repeat(121) }))
  );

  // Create valid track then reject immutable field updates
  await assertSucceeds(tracksCol.doc("track_ok").set(validTrackPayload(ALICE_UID)));
  await assertFails(
    tracksCol.doc("track_ok").update({
      createdAt: new Date(Date.now() - 5000),
      updatedAt: new Date(Date.now() - 100),
    })
  );
  await assertFails(
    tracksCol.doc("track_ok").update({
      sizeBytes: 999999,
      updatedAt: new Date(Date.now() - 100),
    })
  );

  // Reject orphan chunk without parent track
  await assertFails(
    tracksCol.doc("non_existent_track").collection("chunks").doc("chunk_000").set({
      userId: ALICE_UID,
      trackId: "non_existent_track",
      chunkIndex: 0,
      data: makeBlob(aliceDb, "orphan"),
      createdAt: new Date(Date.now() - 500),
    })
  );
});

test("Cross-user isolation: Alice cannot read, list, create, update, or delete Bob's tracks or chunks", async () => {
  await testEnv.withSecurityRulesDisabled(async (context) => {
    const adminDb = context.firestore();
    const bobTrack = adminDb.collection("users").doc(BOB_UID).collection("tracks").doc("bob_track");
    await bobTrack.set(validTrackPayload(BOB_UID));
    await bobTrack.collection("chunks").doc("chunk_000").set({
      userId: BOB_UID,
      trackId: "bob_track",
      chunkIndex: 0,
      data: makeBlob(adminDb, "bob-audio"),
      createdAt: new Date(Date.now() - 5000),
    });
  });

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobTrackRef = aliceDb.collection("users").doc(BOB_UID).collection("tracks").doc("bob_track");

  await assertFails(aliceDb.collection("users").doc(BOB_UID).collection("tracks").get());
  await assertFails(bobTrackRef.get());
  await assertFails(bobTrackRef.update({ title: "Hijacked", updatedAt: new Date(Date.now() - 100) }));
  await assertFails(bobTrackRef.delete());
  await assertFails(bobTrackRef.collection("chunks").get());
  await assertFails(bobTrackRef.collection("chunks").doc("chunk_000").get());
  await assertFails(bobTrackRef.collection("chunks").doc("chunk_000").delete());
});
