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
const EVE_UID = "eve_789";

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

test("Unauthenticated user: cannot read or write users or chats", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("users").get());
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).set({
      userId: ALICE_UID,
      displayName: "Unauth",
      email: "unauth@example.com",
      createdAt: new Date(Date.now() - 1000),
      updatedAt: new Date(Date.now() - 1000),
    })
  );
  await assertFails(unauthDb.collection("chats").get());
});

test("User profile: Alice can create and update own profile, Bob cannot modify Alice", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const created = new Date(Date.now() - 5000);
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).set({
      userId: ALICE_UID,
      displayName: "Alice",
      email: "alice@example.com",
      statusText: "Disponível",
      createdAt: created,
      updatedAt: created,
    })
  );

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).update({
      displayName: "Alice Silva",
      statusText: "Online agora",
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Reject future timestamp tampering
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).update({
      displayName: "Future Alice",
      updatedAt: new Date(Date.now() + 60000),
    })
  );

  // Reject cross-user modification
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).update({
      displayName: "Hacked",
      updatedAt: new Date(Date.now() - 1000),
    })
  );
});

test("Chat room: participant isolation and typing status", async () => {
  const now = new Date(Date.now() - 5000);
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertSucceeds(
    aliceDb.collection("chats").doc("chat_alice_bob").set({
      chatId: "chat_alice_bob",
      participantIds: [ALICE_UID, BOB_UID],
      participantNames: { [ALICE_UID]: "Alice", [BOB_UID]: "Bob" },
      lastMessageSnippet: "Conversa iniciada",
      typingUserIds: [],
      createdAt: now,
      updatedAt: now,
    })
  );

  await assertSucceeds(
    aliceDb.collection("chats").doc("chat_alice_bob").update({
      typingUserIds: [ALICE_UID],
      typingTimestamp: new Date(Date.now() - 1000),
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertSucceeds(bobDb.collection("chats").doc("chat_alice_bob").get());

  // Unfiltered list fails; Eve cannot read
  const eveDb = testEnv.authenticatedContext(EVE_UID).firestore();
  await assertFails(eveDb.collection("chats").doc("chat_alice_bob").get());
  await assertFails(eveDb.collection("chats").get());
});

test("Messages: send plain text, react, mark read, delete own only, Eve blocked", async () => {
  const now = new Date(Date.now() - 5000);
  await testEnv.withSecurityRulesDisabled(async (context) => {
    await context.firestore().collection("chats").doc("chat_alice_bob").set({
      chatId: "chat_alice_bob",
      participantIds: [ALICE_UID, BOB_UID],
      participantNames: { [ALICE_UID]: "Alice", [BOB_UID]: "Bob" },
      createdAt: now,
      updatedAt: now,
    });
  });

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const msgRef = aliceDb.collection("chats").doc("chat_alice_bob").collection("messages").doc("msg_1");
  await assertSucceeds(
    msgRef.set({
      chatId: "chat_alice_bob",
      senderId: ALICE_UID,
      recipientId: BOB_UID,
      participantIds: [ALICE_UID, BOB_UID],
      text: "Oi Bob! Tudo bem?",
      replyToText: "Anterior",
      createdAt: now,
      updatedAt: now,
    })
  );

  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const bobMsgRef = bobDb.collection("chats").doc("chat_alice_bob").collection("messages").doc("msg_1");
  await assertSucceeds(bobMsgRef.get());
  await assertSucceeds(
    bobMsgRef.update({
      readByRecipient: true,
      reactionEmoji: "❤️",
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Bob cannot tamper message text
  await assertFails(
    bobMsgRef.update({
      text: "Texto alterado",
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Bob cannot delete Alice's message
  await assertFails(bobMsgRef.delete());

  // Eve cannot read or query messages
  const eveDb = testEnv.authenticatedContext(EVE_UID).firestore();
  await assertFails(
    eveDb.collection("chats").doc("chat_alice_bob").collection("messages").doc("msg_1").get()
  );

  // Alice can delete her own message
  await assertSucceeds(msgRef.delete());
});

test("File Chunks: Alice uploads chunk, Bob reads, Eve denied, participant can delete", async () => {
  const now = new Date(Date.now() - 5000);
  await testEnv.withSecurityRulesDisabled(async (context) => {
    await context.firestore().collection("chats").doc("chat_alice_bob").set({
      chatId: "chat_alice_bob",
      participantIds: [ALICE_UID, BOB_UID],
      participantNames: { [ALICE_UID]: "Alice", [BOB_UID]: "Bob" },
      createdAt: now,
      updatedAt: now,
    });
    await context.firestore().collection("chats").doc("chat_alice_bob").collection("messages").doc("msg_file").set({
      chatId: "chat_alice_bob",
      senderId: ALICE_UID,
      recipientId: BOB_UID,
      participantIds: [ALICE_UID, BOB_UID],
      text: "",
      fileType: "document",
      fileName: "relatorio.pdf",
      fileSizeBytes: 2048000,
      fileDataBase64: "[CHUNKED]",
      totalChunks: 4,
      createdAt: now,
      updatedAt: now,
    });
  });

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const chunkRef = aliceDb.collection("chats").doc("chat_alice_bob").collection("messages").doc("msg_file").collection("chunks").doc("chunk_0");
  await assertSucceeds(
    chunkRef.set({
      participantIds: [ALICE_UID, BOB_UID],
      chunkIndex: 0,
      totalChunks: 4,
      dataChunk: "Q2h1bmtEYXRhU2FtcGxl",
      createdAt: now,
    })
  );

  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertSucceeds(
    bobDb.collection("chats").doc("chat_alice_bob").collection("messages").doc("msg_file").collection("chunks")
      .where("participantIds", "array-contains", BOB_UID)
      .get()
  );

  const eveDb = testEnv.authenticatedContext(EVE_UID).firestore();
  await assertFails(
    eveDb.collection("chats").doc("chat_alice_bob").collection("messages").doc("msg_file").collection("chunks").doc("chunk_0").get()
  );

  await assertSucceeds(chunkRef.delete());
});
