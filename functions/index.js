/**
 * Haven token minter (P2): signs short-lived LiveKit JWTs so the APK never holds the
 * LIVEKIT_API_SECRET. Callable only by family members for children in their own family
 * (membership is enforced here, mirroring firestore.rules logic in code).
 */
const { onCall, HttpsError } = require("firebase-functions/v2/https");
const admin = require("firebase-admin");
const { getFirestore } = require("firebase-admin/firestore");
const { AccessToken } = require("livekit-server-sdk");

admin.initializeApp();
const db = getFirestore();

const LIVEKIT_URL = (process.env.LIVEKIT_URL || "").trim();
const LIVEKIT_API_KEY = process.env.LIVEKIT_API_KEY || "";
const LIVEKIT_API_SECRET = process.env.LIVEKIT_API_SECRET || "";

exports.mintLiveToken = onCall({ secrets: ["LIVEKIT_URL", "LIVEKIT_API_KEY", "LIVEKIT_API_SECRET"], cors: true }, async (req) => {
  if (!req.auth) throw new HttpsError("unauthenticated", "Sign in first.");
  const familyId = String(req.data?.familyId || "");
  const childId = String(req.data?.childId || "");
  const intent = req.data?.intent === "publisher" ? "publisher" : "viewer";
  if (!familyId || !childId) throw new HttpsError("invalid-argument", "familyId and childId are required.");

  const db = getFirestore();
  const [memberSnap, childSnap] = await Promise.all([
    db.doc(`families/${familyId}/members/${req.auth.uid}`).get(),
    db.doc(`families/${familyId}/children/${childId}`).get(),
  ]);
  if (!childSnap.exists || childSnap.get("retired") === true) throw new HttpsError("not-found", "No such child.");
  const role = memberSnap.get("role");
  const memberChild = memberSnap.get("childId");
  const isParent = role === "parent";
  const isOwnChild = role === "child" && memberChild === childId;
  if (!isParent && !isOwnChild) throw new HttpsError("permission-denied", "Not a member of this family.");
  // Publish right belongs to the child device itself; parents join as viewers.
  const grantPublish = intent === "publisher" && isOwnChild;

  if (!LIVEKIT_URL || !LIVEKIT_API_KEY || !LIVEKIT_API_SECRET) {
    throw new HttpsError("failed-precondition", "LiveKit is not configured on the server yet.");
  }

  const at = new AccessToken(LIVEKIT_API_KEY, LIVEKIT_API_SECRET, {
    identity: req.auth.uid,
    ttl: 4 * 60 * 60, // 4h; sessions outliving the token simply re-mint
  });
  at.addGrant({ room: `${familyId}:${childId}`, canPublish: grantPublish, canSubscribe: true, canPublishData: false });

  return { url: LIVEKIT_URL, token: await at.toJwt() };
});
