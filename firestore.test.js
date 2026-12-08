const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_uid_123";
const BOB_UID = "bob_uid_456";
const CHARLIE_UID = "charlie_uid_789";
const WH_ID = "wh_alice_uid_123";
const JOIN_CODE = "MS482910";

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function pastTimestamp(offsetMs = 5000) {
  return new Date(Date.now() - offsetMs);
}

async function createWarehouseAsAlice(aliceDb) {
  const created = pastTimestamp(10000);
  const batch = aliceDb.batch();
  const whRef = aliceDb.collection("warehouses").doc(WH_ID);
  const memberRef = whRef.collection("members").doc(ALICE_UID);
  batch.set(whRef, {
    warehouseId: WH_ID,
    name: "مستودع المصاحف الشريفة",
    ownerId: ALICE_UID,
    joinCode: JOIN_CODE,
    memberUids: [ALICE_UID],
    createdAt: created,
    updatedAt: created,
  });
  batch.set(memberRef, {
    userId: ALICE_UID,
    warehouseId: WH_ID,
    role: "OWNER",
    fullName: "عبد الحق",
    joinCode: JOIN_CODE,
    createdAt: created,
    updatedAt: created,
  });
  await batch.commit();
}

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

test("Global deny: unauthenticated user and unfiltered queries are rejected", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("warehouses").doc(WH_ID).collection("products").get());
  await assertFails(unauthDb.collection("products").get());

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertFails(aliceDb.collection("products").get());
  // Unfiltered list on shared warehouse subcollection MUST be rejected
  await assertFails(aliceDb.collection("warehouses").doc(WH_ID).collection("products").get());
});

test("User profile: owner create/read/update with activeWarehouseId succeeds; cross-user PII read fails", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const created = pastTimestamp(10000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).set({
      userId: ALICE_UID,
      fullName: "عبد الحق المرابط",
      jobTitle: "المكلف بالمستودع والتسليم",
      email: "user@habous.gov.ma",
      phone: "0600000000",
      activeWarehouseId: WH_ID,
      createdAt: created,
      updatedAt: created,
    })
  );

  await assertSucceeds(aliceDb.collection("users").doc(ALICE_UID).get());
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).update({
      activeWarehouseId: "wh_shared_2",
      updatedAt: pastTimestamp(1000),
    })
  );

  // Cross-user PII read/write denied
  await assertFails(bobDb.collection("users").doc(ALICE_UID).get());
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).update({
      fullName: "مخترق",
      updatedAt: pastTimestamp(1000),
    })
  );
});

test("Shared Warehouse: atomic creation, joinCode verification, and member rejection without valid code", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const charlieDb = testEnv.authenticatedContext(CHARLIE_UID).firestore();
  const created = pastTimestamp(10000);

  // Alice creates warehouse atomically
  await assertSucceeds(createWarehouseAsAlice(aliceDb));

  // Bob cannot read Alice's warehouse before joining
  await assertFails(bobDb.collection("warehouses").doc(WH_ID).get());

  // Charlie fails to join with wrong joinCode
  const badBatch = charlieDb.batch();
  badBatch.set(charlieDb.collection("warehouses").doc(WH_ID).collection("members").doc(CHARLIE_UID), {
    userId: CHARLIE_UID,
    warehouseId: WH_ID,
    role: "MEMBER",
    fullName: "مستخدم غير مصرح",
    joinCode: "WRONG99",
    createdAt: created,
    updatedAt: created,
  });
  badBatch.update(charlieDb.collection("warehouses").doc(WH_ID), {
    memberUids: [ALICE_UID, CHARLIE_UID],
    updatedAt: pastTimestamp(1000),
  });
  await assertFails(badBatch.commit());

  // Bob joins with valid joinCode atomically
  const joinBatch = bobDb.batch();
  joinBatch.set(bobDb.collection("warehouses").doc(WH_ID).collection("members").doc(BOB_UID), {
    userId: BOB_UID,
    warehouseId: WH_ID,
    role: "MEMBER",
    fullName: "مشرف التوزيع",
    joinCode: JOIN_CODE,
    createdAt: created,
    updatedAt: created,
  });
  joinBatch.update(bobDb.collection("warehouses").doc(WH_ID), {
    memberUids: [ALICE_UID, BOB_UID],
    updatedAt: pastTimestamp(1000),
  });
  await assertSucceeds(joinBatch.commit());

  // Now Bob can read the warehouse & query warehouses where memberUids contains Bob
  await assertSucceeds(bobDb.collection("warehouses").doc(WH_ID).get());
  await assertSucceeds(
    bobDb.collection("warehouses").where("memberUids", "array-contains", BOB_UID).get()
  );

  // Charlie still cannot read
  await assertFails(charlieDb.collection("warehouses").doc(WH_ID).get());
});

test("Shared Warehouse Products, Variants, Movements & Destinations: multi-device collaborative sync & zero-trust isolation", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const charlieDb = testEnv.authenticatedContext(CHARLIE_UID).firestore();
  const created = pastTimestamp(10000);

  await createWarehouseAsAlice(aliceDb);

  // Bob joins
  const joinBatch = bobDb.batch();
  joinBatch.set(bobDb.collection("warehouses").doc(WH_ID).collection("members").doc(BOB_UID), {
    userId: BOB_UID,
    warehouseId: WH_ID,
    role: "MEMBER",
    fullName: "مشرف ثان",
    joinCode: JOIN_CODE,
    createdAt: created,
    updatedAt: created,
  });
  joinBatch.update(bobDb.collection("warehouses").doc(WH_ID), {
    memberUids: [ALICE_UID, BOB_UID],
    updatedAt: pastTimestamp(1000),
  });
  await assertSucceeds(joinBatch.commit());

  const whRef = aliceDb.collection("warehouses").doc(WH_ID);
  const prodRefAlice = whRef.collection("products").doc("1001");
  await assertSucceeds(
    prodRefAlice.set({
      localId: 1001,
      userId: ALICE_UID,
      memberUids: [ALICE_UID, BOB_UID],
      nameArabic: "المصحف المحمدي برواية ورش",
      nameFrench: "Mushaf Mohammadi",
      category: "مصحف شريف",
      formatType: "عادي",
      unit: "نسخة",
      packageQuantity: 10,
      minimumStock: 50,
      initialStock: 500,
      notes: "طبعة رسمية",
      active: true,
      updatedAtMillis: Date.now() - 10000,
      createdAt: created,
      updatedAt: created,
    })
  );

  // Bob queries shared products using where("memberUids", "array-contains", BOB_UID)
  const bobProdSnap = await assertSucceeds(
    bobDb.collection("warehouses").doc(WH_ID).collection("products").where("memberUids", "array-contains", BOB_UID).get()
  );
  if (bobProdSnap.size !== 1) {
    throw new Error(`Expected Bob to see 1 shared product, got ${bobProdSnap.size}`);
  }

  // Bob updates shared product (preserving creator userId & createdAt)
  await assertSucceeds(
    bobDb.collection("warehouses").doc(WH_ID).collection("products").doc("1001").update({
      initialStock: 650,
      updatedAtMillis: Date.now(),
      updatedAt: pastTimestamp(1000),
    })
  );

  // Charlie (non-member) receives 0 docs for self-filtered query and PERMISSION_DENIED for unfiltered, cross-user query, doc get, and write
  const charlieSelfSnap = await assertSucceeds(
    charlieDb.collection("warehouses").doc(WH_ID).collection("products").where("memberUids", "array-contains", CHARLIE_UID).get()
  );
  if (charlieSelfSnap.size !== 0) {
    throw new Error(`Expected Charlie to see 0 docs, got ${charlieSelfSnap.size}`);
  }
  await assertFails(
    charlieDb.collection("warehouses").doc(WH_ID).collection("products").get()
  );
  await assertFails(
    charlieDb.collection("warehouses").doc(WH_ID).collection("products").where("memberUids", "array-contains", ALICE_UID).get()
  );
  await assertFails(
    charlieDb.collection("warehouses").doc(WH_ID).collection("products").doc("1001").get()
  );
  await assertFails(
    charlieDb.collection("warehouses").doc(WH_ID).collection("products").doc("1002").set({
      localId: 1002,
      userId: CHARLIE_UID,
      memberUids: [CHARLIE_UID],
      nameArabic: "صنف متسلل",
      category: "مصحف شريف",
      formatType: "عادي",
      unit: "نسخة",
      packageQuantity: 10,
      minimumStock: 10,
      initialStock: 10,
      active: true,
      updatedAtMillis: Date.now(),
      createdAt: created,
      updatedAt: created,
    })
  );

  // Variant, Destination, Movement by Bob in shared warehouse
  const bobWhRef = bobDb.collection("warehouses").doc(WH_ID);
  await assertSucceeds(
    bobWhRef.collection("variants").doc("2001").set({
      localId: 2001,
      userId: BOB_UID,
      memberUids: [ALICE_UID, BOB_UID],
      productId: 1001,
      nameArabic: "الفرنسية",
      nameFrench: "Français",
      code: "FR",
      initialStock: 100,
      minimumStock: 20,
      packageQuantity: 10,
      notes: "",
      active: true,
      updatedAtMillis: Date.now(),
      createdAt: created,
      updatedAt: created,
    })
  );

  await assertSucceeds(
    bobWhRef.collection("destinations").doc("3001").set({
      localId: 3001,
      userId: BOB_UID,
      memberUids: [ALICE_UID, BOB_UID],
      name: "مسجد الفتح",
      type: "مسجد",
      commune: "الدريوش",
      province: "الدريوش",
      address: "حي الفتح",
      contactPerson: "الإمام",
      phone: "0600000001",
      notes: "",
      updatedAtMillis: Date.now(),
      createdAt: created,
      updatedAt: created,
    })
  );

  const moveRef = bobWhRef.collection("movements").doc("4001");
  await assertSucceeds(
    moveRef.set({
      localId: 4001,
      userId: BOB_UID,
      memberUids: [ALICE_UID, BOB_UID],
      productId: 1001,
      movementType: "ADJUSTMENT",
      quantity: -5,
      packageCount: 1,
      dateMillis: Date.now() - 5000,
      dateFormatted: "2026-11-24",
      reason: "تلف طفيف",
      responsiblePerson: "المكلف بالمستودع",
      referenceNumber: "ADJ-001",
      isReversed: false,
      isDeleted: false,
      updatedAtMillis: Date.now(),
      createdAt: created,
      updatedAt: created,
    })
  );

  // Alice sees Bob's movement and reverses it
  await assertSucceeds(
    whRef.collection("movements").where("memberUids", "array-contains", ALICE_UID).get()
  );
  await assertSucceeds(
    whRef.collection("movements").doc("4001").update({
      isReversed: true,
      reversedByMovementId: 4002,
      updatedAtMillis: Date.now(),
      updatedAt: pastTimestamp(500),
    })
  );

  // Health probe inside warehouse succeeds for member and rejects update
  const probeRef = whRef.collection("health_probes").doc("health_probe_1");
  await assertSucceeds(
    probeRef.set({
      userId: ALICE_UID,
      probeId: "health_probe_1",
      createdAt: created,
    })
  );
  await assertFails(probeRef.update({ probeId: "tampered" }));
  await assertSucceeds(probeRef.delete());

  // Non-existent doc get by member returns cleanly (null doc), rejected for non-member
  await assertSucceeds(whRef.collection("products").doc("99999").get());
  await assertFails(charlieDb.collection("warehouses").doc(WH_ID).collection("products").doc("99999").get());
});

test("Shared Warehouse: verified member can list and update pre-join docs missing memberUids; non-member remains denied", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const charlieDb = testEnv.authenticatedContext(CHARLIE_UID).firestore();
  const created = pastTimestamp(10000);

  await createWarehouseAsAlice(aliceDb);

  // Alice creates a product BEFORE Bob joins (only ALICE_UID in memberUids)
  const whRef = aliceDb.collection("warehouses").doc(WH_ID);
  await assertSucceeds(
    whRef.collection("products").doc("1099").set({
      localId: 1099,
      userId: ALICE_UID,
      memberUids: [ALICE_UID],
      nameArabic: "مصحف قبل انضمام العضو",
      category: "مصحف شريف",
      formatType: "عادي",
      unit: "نسخة",
      packageQuantity: 10,
      minimumStock: 20,
      initialStock: 300,
      active: true,
      updatedAtMillis: Date.now() - 5000,
      createdAt: created,
      updatedAt: created,
    })
  );

  // Bob joins while Alice is offline (so doc 1099 still has memberUids: [ALICE_UID])
  const joinBatch = bobDb.batch();
  joinBatch.set(bobDb.collection("warehouses").doc(WH_ID).collection("members").doc(BOB_UID), {
    userId: BOB_UID,
    warehouseId: WH_ID,
    role: "MEMBER",
    fullName: "عضو جديد",
    joinCode: JOIN_CODE,
    createdAt: created,
    updatedAt: created,
  });
  joinBatch.update(bobDb.collection("warehouses").doc(WH_ID), {
    memberUids: [ALICE_UID, BOB_UID],
    updatedAt: pastTimestamp(1000),
  });
  await assertSucceeds(joinBatch.commit());

  // Bob lists warehouse products directly without waiting for Alice's backfill
  const bobSnap = await assertSucceeds(
    bobDb.collection("warehouses").doc(WH_ID).collection("products").get()
  );
  if (bobSnap.size !== 1) {
    throw new Error(`Expected Bob to see 1 pre-join product, got ${bobSnap.size}`);
  }

  // Bob can update doc 1099 (including adding himself to memberUids)
  await assertSucceeds(
    bobDb.collection("warehouses").doc(WH_ID).collection("products").doc("1099").update({
      memberUids: [ALICE_UID, BOB_UID],
      initialStock: 350,
      updatedAtMillis: Date.now(),
      updatedAt: pastTimestamp(500),
    })
  );

  // Charlie (non-member) is still rejected
  await assertFails(
    charlieDb.collection("warehouses").doc(WH_ID).collection("products").get()
  );
  await assertFails(
    charlieDb.collection("warehouses").doc(WH_ID).collection("products").doc("1099").update({
      memberUids: [ALICE_UID, CHARLIE_UID],
      updatedAt: pastTimestamp(500),
    })
  );
});

