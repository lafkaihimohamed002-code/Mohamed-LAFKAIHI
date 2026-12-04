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

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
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

test("Unauthenticated user cannot read or write conversations or messages", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("conversations").get()
  );
  await assertFails(
    unauthDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("conversations")
      .doc("conv_1")
      .set({
        userId: ALICE_UID,
        title: "Test",
        lastMessagePreview: "Bonjour",
        messageCount: 1,
        createdAt: new Date(Date.now() - 1000),
        updatedAt: new Date(Date.now() - 1000),
      })
  );
});

test("Authenticated owner can create conversation and messages atomically, update summary, and query", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const created = new Date(Date.now() - 5000);

  const convRef = aliceDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("conversations")
    .doc("conv_1");

  const msgRef = convRef.collection("messages").doc("msg_1");

  const batch = aliceDb.batch();
  batch.set(convRef, {
    userId: ALICE_UID,
    title: "Explique l'IA",
    lastMessagePreview: "Explique-moi l'IA simplement",
    messageCount: 1,
    createdAt: created,
    updatedAt: created,
  });
  batch.set(msgRef, {
    userId: ALICE_UID,
    conversationId: "conv_1",
    role: "user",
    text: "Explique-moi l'IA simplement",
    attachmentNames: [],
    attachmentKinds: [],
    hasError: false,
    createdAt: created,
  });
  await assertSucceeds(batch.commit());

  // Voice message with optional voiceDurationSec
  await assertSucceeds(
    convRef.collection("messages").doc("msg_2").set({
      userId: ALICE_UID,
      conversationId: "conv_1",
      role: "user",
      text: "Salut Lumen",
      attachmentNames: [],
      attachmentKinds: [],
      voiceDurationSec: 4,
      hasError: false,
      createdAt: new Date(Date.now() - 2000),
    })
  );

  // Partial update on conversation preserving createdAt & userId
  await assertSucceeds(
    convRef.update({
      lastMessagePreview: "Voici une explication simple...",
      messageCount: 2,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Query conversations and messages matching Kotlin queries
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("conversations")
      .orderBy("updatedAt", "desc")
      .get()
  );
  await assertSucceeds(
    convRef.collection("messages").orderBy("createdAt", "asc").get()
  );
});

test("Rejects ghost fields, @DocumentId id field, immutable createdAt change, and orphaned message", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const created = new Date(Date.now() - 5000);

  // Rejects extra id field
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("conversations")
      .doc("conv_bad_id")
      .set({
        id: "conv_bad_id",
        userId: ALICE_UID,
        title: "Test",
        lastMessagePreview: "Bonjour",
        messageCount: 1,
        createdAt: created,
        updatedAt: created,
      })
  );

  // Rejects orphaned message without parent conversation
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("conversations")
      .doc("missing_conv")
      .collection("messages")
      .doc("msg_orphan")
      .set({
        userId: ALICE_UID,
        conversationId: "missing_conv",
        role: "user",
        text: "Orphan",
        attachmentNames: [],
        attachmentKinds: [],
        hasError: false,
        createdAt: created,
      })
  );

  // Create valid conversation then try mutating createdAt or adding ghost field
  const convRef = aliceDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("conversations")
    .doc("conv_valid");
  await assertSucceeds(
    convRef.set({
      userId: ALICE_UID,
      title: "Valide",
      lastMessagePreview: "Salut",
      messageCount: 1,
      createdAt: created,
      updatedAt: created,
    })
  );

  await assertFails(
    convRef.update({
      createdAt: new Date(Date.now() - 1000),
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  await assertFails(
    convRef.update({
      isVerified: true,
      updatedAt: new Date(Date.now() - 1000),
    })
  );
});

test("Cross-user isolation blocks Bob from reading or modifying Alice's conversations or messages", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const aliceConv = ctx
      .firestore()
      .collection("users")
      .doc(ALICE_UID)
      .collection("conversations")
      .doc("conv_alice");
    await aliceConv.set({
      userId: ALICE_UID,
      title: "Secret",
      lastMessagePreview: "Privé",
      messageCount: 1,
      createdAt: new Date(Date.now() - 5000),
      updatedAt: new Date(Date.now() - 5000),
    });
    await aliceConv.collection("messages").doc("m1").set({
      userId: ALICE_UID,
      conversationId: "conv_alice",
      role: "user",
      text: "Privé",
      attachmentNames: [],
      attachmentKinds: [],
      hasError: false,
      createdAt: new Date(Date.now() - 5000),
    });
  });

  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("conversations").get()
  );
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("conversations")
      .doc("conv_alice")
      .collection("messages")
      .get()
  );
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("conversations")
      .doc("conv_alice")
      .delete()
  );
});
