const crypto = require("node:crypto");

/**
 * ECDH (prime256v1) + AES-256-GCM transport encryption & device pairing helper
 * for local Wi-Fi peer sync and Bluetooth frames.
 */
function createDeviceIdentity() {
  const ecdh = crypto.createECDH("prime256v1");
  ecdh.generateKeys();
  const publicKeyHex = ecdh.getPublicKey("hex", "compressed");
  const fingerprint = crypto
    .createHash("sha256")
    .update(publicKeyHex)
    .digest("hex")
    .slice(0, 8)
    .toUpperCase();

  function deriveSharedKey(peerPublicKeyHex) {
    const secret = ecdh.computeSecret(Buffer.from(peerPublicKeyHex, "hex"));
    return crypto.createHash("sha256").update(secret).digest();
  }

  function getPairingCode(peerPublicKeyHex) {
    const sorted = [publicKeyHex, peerPublicKeyHex].sort().join(":");
    const digest = crypto.createHash("sha256").update(sorted).digest();
    const num = digest.readUInt32BE(0) % 1000000;
    return String(num).padStart(6, "0");
  }

  return {
    publicKeyHex,
    fingerprint,
    deriveSharedKey,
    getPairingCode,
  };
}

function encryptPayload(key32, dataObj) {
  const iv = crypto.randomBytes(12);
  const cipher = crypto.createCipheriv("aes-256-gcm", key32, iv);
  const plaintext = Buffer.from(JSON.stringify(dataObj), "utf8");
  const encrypted = Buffer.concat([cipher.update(plaintext), cipher.final()]);
  const tag = cipher.getAuthTag();
  return {
    v: 1,
    iv: iv.toString("hex"),
    tag: tag.toString("hex"),
    ct: encrypted.toString("hex"),
  };
}

function decryptPayload(key32, frame) {
  if (!frame || frame.v !== 1 || !frame.iv || !frame.tag || !frame.ct) {
    throw new Error("Invalid encrypted frame");
  }
  const decipher = crypto.createDecipheriv(
    "aes-256-gcm",
    key32,
    Buffer.from(frame.iv, "hex")
  );
  decipher.setAuthTag(Buffer.from(frame.tag, "hex"));
  const decrypted = Buffer.concat([
    decipher.update(Buffer.from(frame.ct, "hex")),
    decipher.final(),
  ]);
  return JSON.parse(decrypted.toString("utf8"));
}

module.exports = {
  createDeviceIdentity,
  encryptPayload,
  decryptPayload,
};
