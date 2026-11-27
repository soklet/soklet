#!/usr/bin/env node

import { isMainModule, requireSokletReleaseVersion, sokletJarVersion, sokletPomVersion, verifySokletClassifier } from './soklet-artifact.mjs';
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import {
  closeSync,
  constants as fsConstants,
  existsSync,
  fstatSync,
  fsyncSync,
  lstatSync,
  mkdirSync,
  mkdtempSync,
  openSync,
  readFileSync,
  realpathSync,
  renameSync,
  rmSync,
  statSync,
  writeFileSync,
} from 'node:fs';
import { basename, dirname, isAbsolute, join, resolve } from 'node:path';
import { performance } from 'node:perf_hooks';
import { fileURLToPath } from 'node:url';
const COMMIT_PATTERN = /^[0-9a-f]{40}$/;
const SHA256_PATTERN = /^[0-9a-f]{64}$/;
const FINGERPRINT_PATTERN = /^(?:[0-9A-F]{40}|[0-9A-F]{64})$/;
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const TOKEN_PATTERN = /^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/;

const PREPARATION_NAME = 'promotion-preparation.json';
const PUBLISHED_EVIDENCE_NAME = 'central-published-evidence.json';
const PROMOTION_HELPER_PATH = fileURLToPath(import.meta.url);
const PROMOTION_WRAPPER_PATH = join(dirname(PROMOTION_HELPER_PATH), 'promote-release-candidate.sh');

export const CENTRAL_UPLOAD_URL =
  'https://central.sonatype.com/api/v1/publisher/upload?publishingType=USER_MANAGED';
export const CENTRAL_STATUS_BASE_URL =
  'https://central.sonatype.com/api/v1/publisher/status?id=';
const CENTRAL_REPOSITORY_ROOT = 'https://repo1.maven.org/maven2/';

function releaseLayout(version) {
  requireSokletReleaseVersion(version);
  const prefix = `soklet-${version}`;
  const directory = `com/soklet/soklet/${version}`;
  const files = {
    pom: `${prefix}.pom`,
    mainJar: `${prefix}.jar`,
    sourcesJar: `${prefix}-sources.jar`,
    javadocJar: `${prefix}-javadoc.jar`,
  };
  const artifacts = Object.fromEntries(Object.entries(files).map(([key, bundleName]) => [key, {
    bundleName,
    evidenceName: key === 'pom' ? 'pom.xml' : bundleName,
    url: `${CENTRAL_REPOSITORY_ROOT}${directory}/${bundleName}`,
  }]));
  return {
    coordinates: { artifactId: 'soklet', groupId: 'com.soklet', packaging: 'jar', version },
    directory,
    bundleName: `${prefix}-central-bundle.zip`,
    artifacts,
  };
}

const CHECKSUM_ALGORITHMS = Object.freeze([
  Object.freeze({ extension: 'md5', nodeName: 'md5' }),
  Object.freeze({ extension: 'sha1', nodeName: 'sha1' }),
  Object.freeze({ extension: 'sha256', nodeName: 'sha256' }),
  Object.freeze({ extension: 'sha512', nodeName: 'sha512' }),
]);

const ZIP_FLAG_UTF8 = 0x0800;
const ZIP_METHOD_STORED = 0;
const ZIP_DOS_TIME = 0;
const ZIP_DOS_DATE = 0x21;
const ZIP_VERSION = 20;
const ZIP_VERSION_MADE_BY = (3 << 8) | ZIP_VERSION;
const ZIP_EXTERNAL_ATTRIBUTES = (0o100644 << 16) >>> 0;
const MAX_RESPONSE_BYTES = 64 * 1024;
const MAX_BUNDLE_BYTES = 1024 * 1024 * 1024;
function fail(message) {
  throw new Error(message);
}

function requireExactKeys(value, keys, description) {
  if (value === null || typeof value !== 'object' || Array.isArray(value))
    fail(`${description} must be an object`);

  const actual = Object.keys(value).sort();
  const expected = [...keys].sort();
  if (JSON.stringify(actual) !== JSON.stringify(expected))
    fail(`${description} keys must be exactly: ${expected.join(', ')}`);
}

function requireTrimmedString(value, description) {
  if (typeof value !== 'string' || value === '' || value.trim() !== value)
    fail(`${description} must be a non-empty, trimmed string`);
}

function requirePositiveSafeInteger(value, description) {
  if (!Number.isSafeInteger(value) || value <= 0)
    fail(`${description} must be a positive safe integer`);
}

function digest(algorithm, bytes) {
  return createHash(algorithm).update(bytes).digest('hex');
}

function sha256(bytes) {
  return digest('sha256', bytes);
}

function canonicalize(value) {
  if (Array.isArray(value))
    return value.map(canonicalize);

  if (value !== null && typeof value === 'object') {
    return Object.fromEntries(
      Object.keys(value).sort().map((key) => [key, canonicalize(value[key])]),
    );
  }

  return value;
}

export function canonicalJsonBytes(value) {
  return Buffer.from(`${JSON.stringify(canonicalize(value), null, 2)}\n`, 'utf8');
}

function readRegularFile(path, description) {
  const absolutePath = resolve(path);
  let descriptor;

  try {
    descriptor = openSync(absolutePath, fsConstants.O_RDONLY | fsConstants.O_NOFOLLOW);
  } catch {
    fail(`${description} must be a readable, regular, nonsymlink file: ${absolutePath}`);
  }

  try {
    const stats = fstatSync(descriptor);
    if (!stats.isFile())
      fail(`${description} must be a regular file: ${absolutePath}`);

    return {
      absolutePath,
      bytes: readFileSync(descriptor),
      identity: `${stats.dev}:${stats.ino}`,
      mode: stats.mode,
      uid: stats.uid,
    };
  } finally {
    closeSync(descriptor);
  }
}

function parseCanonicalJson(path, expectedSha256, description, requireCanonical = true) {
  if (!SHA256_PATTERN.test(expectedSha256))
    fail(`${description} SHA-256 must contain exactly 64 lowercase hexadecimal characters`);

  const file = readRegularFile(path, description);
  if (sha256(file.bytes) !== expectedSha256)
    fail(`${description} does not match the independently supplied SHA-256`);

  const text = file.bytes.toString('utf8');
  if (Buffer.from(text, 'utf8').compare(file.bytes) !== 0)
    fail(`${description} must be UTF-8`);

  let value;
  try {
    value = JSON.parse(text);
  } catch {
    fail(`${description} must be valid JSON`);
  }

  if (requireCanonical && canonicalJsonBytes(value).compare(file.bytes) !== 0)
    fail(`${description} must use the exact canonical JSON encoding`);

  return { ...file, value };
}

function writeNewFile(path, bytes) {
  mkdirSync(dirname(path), { recursive: true });
  writeFileSync(path, bytes, { flag: 'wx' });
}

function writeCanonicalJson(path, value) {
  writeNewFile(path, canonicalJsonBytes(value));
}

function syncDirectory(path) {
  const descriptor = openSync(path, fsConstants.O_RDONLY);
  try {
    fsyncSync(descriptor);
  } finally {
    closeSync(descriptor);
  }
}

function reserveEvidenceFile(path, description) {
  const absolutePath = resolve(path);
  const parent = dirname(absolutePath);
  mkdirSync(parent, { recursive: true });
  let descriptor;
  let created = false;
  try {
    descriptor = openSync(
      absolutePath,
      fsConstants.O_WRONLY | fsConstants.O_CREAT | fsConstants.O_EXCL | fsConstants.O_NOFOLLOW,
      0o600,
    );
    created = true;
    syncDirectory(parent);
  } catch {
    if (descriptor !== undefined)
      closeSync(descriptor);
    if (created)
      rmSync(absolutePath, { force: true });
    fail(`Refusing to overwrite or use unwritable ${description}: ${absolutePath}`);
  }
  return { absolutePath, committed: false, descriptor };
}

function commitReservedEvidence(reservation, value) {
  if (reservation.descriptor === undefined)
    fail('Promotion evidence reservation is not writable');
  closeSync(reservation.descriptor);
  reservation.descriptor = undefined;
  const parent = dirname(reservation.absolutePath);
  const temporaryDirectory = mkdtempSync(
    join(parent, `.${basename(reservation.absolutePath)}.incomplete-`),
  );
  try {
    const temporaryPath = join(temporaryDirectory, 'evidence.json');
    const descriptor = openSync(
      temporaryPath,
      fsConstants.O_WRONLY | fsConstants.O_CREAT | fsConstants.O_EXCL | fsConstants.O_NOFOLLOW,
      0o600,
    );
    try {
      writeFileSync(descriptor, canonicalJsonBytes(value));
      fsyncSync(descriptor);
    } finally {
      closeSync(descriptor);
    }
    renameSync(temporaryPath, reservation.absolutePath);
    reservation.committed = true;
    syncDirectory(parent);
  } finally {
    rmSync(temporaryDirectory, { force: true, recursive: true });
  }
}

function abandonEvidenceReservation(reservation) {
  if (reservation === undefined)
    return;
  if (reservation.descriptor !== undefined) {
    closeSync(reservation.descriptor);
    reservation.descriptor = undefined;
  }
  rmSync(reservation.absolutePath, { force: true });
}

function compareAscii(left, right) {
  return left < right ? -1 : left > right ? 1 : 0;
}

function requireCoordinates(value, description, version = value?.version) {
  requireExactKeys(value, ['artifactId', 'groupId', 'packaging', 'version'], description);
  const layout = releaseLayout(version);
  if (JSON.stringify(value) !== JSON.stringify(layout.coordinates))
    fail(`${description} must be com.soklet:soklet:${version} with JAR packaging`);
  return layout;
}

function loadCandidateArtifacts(paths) {
  const pom = readRegularFile(paths.pom, 'candidate pom');
  const layout = releaseLayout(sokletPomVersion(pom.bytes));
  const seenIdentities = new Set();
  const artifacts = {};

  for (const [key, specification] of Object.entries(layout.artifacts)) {
    const file = key === 'pom' ? pom : readRegularFile(paths[key], `candidate ${key}`);
    if (basename(file.absolutePath) !== specification.evidenceName)
      fail(`Candidate ${key} file name must be exactly ${specification.evidenceName}`);
    if (seenIdentities.has(file.identity))
      fail('The four candidate artifact paths must identify four distinct files');
    seenIdentities.add(file.identity);

    if (key === 'mainJar') {
      if (sokletJarVersion(file.bytes, { publishingBuild: true, expectedPom: pom.bytes }) !== layout.coordinates.version)
        fail('Soklet main JAR Maven coordinates do not match the candidate POM');
    } else if (key !== 'pom') {
      verifySokletClassifier(file.bytes, key, pom.bytes);
    }

    artifacts[key] = Object.freeze({ ...file, specification });
  }

  return { artifacts, layout };
}

// Record the tools actually used without pinning later operations to this source revision.
function observedPromotionTools() {
  return Object.freeze(Object.fromEntries([
    ['helper', PROMOTION_HELPER_PATH],
    ['wrapper', PROMOTION_WRAPPER_PATH],
    ['artifacts', join(dirname(PROMOTION_HELPER_PATH), 'soklet-artifact.mjs')],
  ].map(([name, path]) => {
    const file = readRegularFile(path, `promotion ${name}`);
    return [name, Object.freeze({
      bytes: file.bytes.length,
      fileName: basename(file.absolutePath),
      sha256: sha256(file.bytes),
    })];
  })));
}

function validateSignerPath(path) {
  if (!isAbsolute(path))
    fail('The GPG executable path must be absolute');

  const absolutePath = resolve(path);
  let stats;
  try {
    stats = lstatSync(absolutePath);
  } catch {
    fail(`Missing GPG executable: ${absolutePath}`);
  }
  if (!stats.isFile() || stats.isSymbolicLink() || (stats.mode & 0o111) === 0)
    fail(`GPG executable must be an executable, regular, nonsymlink file: ${absolutePath}`);
  return realpathSync(absolutePath);
}

function runSigner(executable, args, operation) {
  const result = spawnSync(executable, args, {
    encoding: 'utf8',
    env: process.env,
    maxBuffer: 1024 * 1024,
    stdio: ['ignore', 'pipe', 'pipe'],
    timeout: 120_000,
    killSignal: 'SIGKILL',
  });
  if (result.error !== undefined || result.status !== 0)
    fail(`GPG ${operation} failed`);
  return result;
}

function requireArmoredSignature(bytes, description) {
  const text = bytes.toString('ascii');
  if (Buffer.from(text, 'ascii').compare(bytes) !== 0
      || !text.startsWith('-----BEGIN PGP SIGNATURE-----\n')
      || !text.endsWith('-----END PGP SIGNATURE-----\n')) {
    fail(`${description} is not an ASCII-armored detached signature`);
  }
}

function signAndVerify(executable, fingerprint, artifactPath, signaturePath, expectedArtifactSha256) {
  runSigner(
    executable,
    [
      '--no-options',
      '--batch',
      '--armor',
      '--detach-sign',
      '--local-user',
      `${fingerprint}!`,
      '--output',
      signaturePath,
      artifactPath,
    ],
    'detached-signature creation',
  );

  const artifact = readRegularFile(artifactPath, 'staged candidate artifact after signing');
  if (sha256(artifact.bytes) !== expectedArtifactSha256)
    fail('GPG modified a staged candidate artifact');

  const signature = readRegularFile(signaturePath, 'detached armored signature');
  requireArmoredSignature(signature.bytes, 'GPG output');

  const verification = runSigner(
    executable,
    [
      '--no-options',
      '--batch',
      '--status-fd',
      '1',
      '--verify',
      signaturePath,
      artifactPath,
    ],
    'detached-signature verification',
  );
  const match = /^\[GNUPG:\] VALIDSIG ([0-9A-F]{40}|[0-9A-F]{64})\b/m.exec(
    verification.stdout.toUpperCase(),
  );
  if (match === null || match[1] !== fingerprint)
    fail('Detached signature was not made by the exact supplied full fingerprint');

  return signature.bytes;
}

let crcTable;
function crc32(bytes) {
  if (crcTable === undefined) {
    crcTable = new Uint32Array(256);
    for (let value = 0; value < 256; ++value) {
      let remainder = value;
      for (let bit = 0; bit < 8; ++bit)
        remainder = (remainder & 1) === 1 ? (remainder >>> 1) ^ 0xedb88320 : remainder >>> 1;
      crcTable[value] = remainder >>> 0;
    }
  }

  let value = 0xffffffff;
  for (const byte of bytes)
    value = crcTable[(value ^ byte) & 0xff] ^ (value >>> 8);
  return (value ^ 0xffffffff) >>> 0;
}

function requireSafeZipPath(path) {
  if (!/^[A-Za-z0-9._/-]+$/.test(path) || path.startsWith('/') || path.endsWith('/')
      || path.split('/').some((component) => component === '' || component === '.' || component === '..')) {
    fail(`Unsafe bundle entry path: ${path}`);
  }
}

export function createDeterministicZip(entries) {
  if (!Array.isArray(entries) || entries.length === 0 || entries.length > 0xffff)
    fail('ZIP entries must be a non-empty array within classic ZIP limits');

  const sorted = [...entries].sort((left, right) => compareAscii(left.path, right.path));
  const seen = new Set();
  const localParts = [];
  const centralParts = [];
  let offset = 0;

  for (const entry of sorted) {
    requireSafeZipPath(entry.path);
    if (seen.has(entry.path))
      fail(`Duplicate bundle entry path: ${entry.path}`);
    seen.add(entry.path);
    if (!Buffer.isBuffer(entry.bytes))
      fail(`Bundle entry ${entry.path} must be a Buffer`);
    if (entry.bytes.length > 0xffffffff)
      fail(`Bundle entry ${entry.path} exceeds classic ZIP limits`);

    const name = Buffer.from(entry.path, 'utf8');
    const checksum = crc32(entry.bytes);
    const local = Buffer.alloc(30);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(ZIP_VERSION, 4);
    local.writeUInt16LE(ZIP_FLAG_UTF8, 6);
    local.writeUInt16LE(ZIP_METHOD_STORED, 8);
    local.writeUInt16LE(ZIP_DOS_TIME, 10);
    local.writeUInt16LE(ZIP_DOS_DATE, 12);
    local.writeUInt32LE(checksum, 14);
    local.writeUInt32LE(entry.bytes.length, 18);
    local.writeUInt32LE(entry.bytes.length, 22);
    local.writeUInt16LE(name.length, 26);
    local.writeUInt16LE(0, 28);
    localParts.push(local, name, entry.bytes);

    const central = Buffer.alloc(46);
    central.writeUInt32LE(0x02014b50, 0);
    central.writeUInt16LE(ZIP_VERSION_MADE_BY, 4);
    central.writeUInt16LE(ZIP_VERSION, 6);
    central.writeUInt16LE(ZIP_FLAG_UTF8, 8);
    central.writeUInt16LE(ZIP_METHOD_STORED, 10);
    central.writeUInt16LE(ZIP_DOS_TIME, 12);
    central.writeUInt16LE(ZIP_DOS_DATE, 14);
    central.writeUInt32LE(checksum, 16);
    central.writeUInt32LE(entry.bytes.length, 20);
    central.writeUInt32LE(entry.bytes.length, 24);
    central.writeUInt16LE(name.length, 28);
    central.writeUInt16LE(0, 30);
    central.writeUInt16LE(0, 32);
    central.writeUInt16LE(0, 34);
    central.writeUInt16LE(0, 36);
    central.writeUInt32LE(ZIP_EXTERNAL_ATTRIBUTES, 38);
    central.writeUInt32LE(offset, 42);
    centralParts.push(central, name);

    offset += local.length + name.length + entry.bytes.length;
    if (offset > 0xffffffff)
      fail('Bundle local entries exceed classic ZIP limits');
  }

  const centralDirectory = Buffer.concat(centralParts);
  if (centralDirectory.length > 0xffffffff || offset + centralDirectory.length > 0xffffffff)
    fail('Bundle central directory exceeds classic ZIP limits');

  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0);
  end.writeUInt16LE(0, 4);
  end.writeUInt16LE(0, 6);
  end.writeUInt16LE(sorted.length, 8);
  end.writeUInt16LE(sorted.length, 10);
  end.writeUInt32LE(centralDirectory.length, 12);
  end.writeUInt32LE(offset, 16);
  end.writeUInt16LE(0, 20);

  return Buffer.concat([...localParts, centralDirectory, end]);
}

export function readDeterministicZip(bytes) {
  if (!Buffer.isBuffer(bytes) || bytes.length < 22)
    fail('Central bundle is not a classic ZIP file');

  const endOffset = bytes.length - 22;
  if (bytes.readUInt32LE(endOffset) !== 0x06054b50
      || bytes.readUInt16LE(endOffset + 4) !== 0
      || bytes.readUInt16LE(endOffset + 6) !== 0
      || bytes.readUInt16LE(endOffset + 20) !== 0) {
    fail('Central bundle must have one deterministic, comment-free ZIP directory');
  }

  const count = bytes.readUInt16LE(endOffset + 8);
  if (count === 0 || count !== bytes.readUInt16LE(endOffset + 10))
    fail('Central bundle ZIP entry counts are invalid');
  const centralSize = bytes.readUInt32LE(endOffset + 12);
  const centralOffset = bytes.readUInt32LE(endOffset + 16);
  if (centralOffset + centralSize !== endOffset)
    fail('Central bundle ZIP directory boundaries are invalid');

  const entries = [];
  let cursor = centralOffset;
  let expectedLocalOffset = 0;
  for (let index = 0; index < count; ++index) {
    if (cursor + 46 > endOffset || bytes.readUInt32LE(cursor) !== 0x02014b50)
      fail('Central bundle ZIP directory entry is invalid');

    const nameLength = bytes.readUInt16LE(cursor + 28);
    const extraLength = bytes.readUInt16LE(cursor + 30);
    const commentLength = bytes.readUInt16LE(cursor + 32);
    const localOffset = bytes.readUInt32LE(cursor + 42);
    const size = bytes.readUInt32LE(cursor + 24);
    const checksum = bytes.readUInt32LE(cursor + 16);
    if (bytes.readUInt16LE(cursor + 4) !== ZIP_VERSION_MADE_BY
        || bytes.readUInt16LE(cursor + 6) !== ZIP_VERSION
        || bytes.readUInt16LE(cursor + 8) !== ZIP_FLAG_UTF8
        || bytes.readUInt16LE(cursor + 10) !== ZIP_METHOD_STORED
        || bytes.readUInt16LE(cursor + 12) !== ZIP_DOS_TIME
        || bytes.readUInt16LE(cursor + 14) !== ZIP_DOS_DATE
        || bytes.readUInt32LE(cursor + 20) !== size
        || extraLength !== 0 || commentLength !== 0
        || bytes.readUInt16LE(cursor + 34) !== 0
        || bytes.readUInt16LE(cursor + 36) !== 0
        || bytes.readUInt32LE(cursor + 38) !== ZIP_EXTERNAL_ATTRIBUTES
        || localOffset !== expectedLocalOffset) {
      fail('Central bundle ZIP metadata is not deterministic');
    }

    const nameStart = cursor + 46;
    const nameEnd = nameStart + nameLength;
    if (nameEnd > endOffset)
      fail('Central bundle ZIP entry name is truncated');
    const path = bytes.subarray(nameStart, nameEnd).toString('utf8');
    if (Buffer.from(path, 'utf8').compare(bytes.subarray(nameStart, nameEnd)) !== 0)
      fail('Central bundle ZIP entry name is not UTF-8');
    requireSafeZipPath(path);

    if (localOffset + 30 > centralOffset || bytes.readUInt32LE(localOffset) !== 0x04034b50)
      fail('Central bundle ZIP local entry is invalid');
    const localNameLength = bytes.readUInt16LE(localOffset + 26);
    const localExtraLength = bytes.readUInt16LE(localOffset + 28);
    const localNameStart = localOffset + 30;
    const localNameEnd = localNameStart + localNameLength;
    const dataStart = localNameEnd + localExtraLength;
    const dataEnd = dataStart + size;
    if (bytes.readUInt16LE(localOffset + 4) !== ZIP_VERSION
        || bytes.readUInt16LE(localOffset + 6) !== ZIP_FLAG_UTF8
        || bytes.readUInt16LE(localOffset + 8) !== ZIP_METHOD_STORED
        || bytes.readUInt16LE(localOffset + 10) !== ZIP_DOS_TIME
        || bytes.readUInt16LE(localOffset + 12) !== ZIP_DOS_DATE
        || bytes.readUInt32LE(localOffset + 14) !== checksum
        || bytes.readUInt32LE(localOffset + 18) !== size
        || bytes.readUInt32LE(localOffset + 22) !== size
        || localExtraLength !== 0 || localNameLength !== nameLength
        || dataEnd > centralOffset
        || bytes.subarray(localNameStart, localNameEnd).compare(bytes.subarray(nameStart, nameEnd)) !== 0) {
      fail('Central bundle ZIP local metadata does not match its directory');
    }

    const data = Buffer.from(bytes.subarray(dataStart, dataEnd));
    if (crc32(data) !== checksum)
      fail(`Central bundle ZIP entry CRC is invalid: ${path}`);
    entries.push(Object.freeze({ path, bytes: data }));
    expectedLocalOffset = dataEnd;
    cursor = nameEnd + extraLength + commentLength;
  }

  if (cursor !== endOffset || expectedLocalOffset !== centralOffset)
    fail('Central bundle ZIP contains unaccounted bytes');
  const paths = entries.map((entry) => entry.path);
  const sortedPaths = [...paths].sort(compareAscii);
  if (new Set(paths).size !== paths.length || JSON.stringify(paths) !== JSON.stringify(sortedPaths))
    fail('Central bundle ZIP entries must be unique and ASCII-sorted');

  return Object.freeze(entries);
}

function entryEvidence(entry) {
  return Object.freeze({
    bytes: entry.bytes.length,
    path: entry.path,
    sha256: sha256(entry.bytes),
  });
}

function preparationArtifactRecord(key, source, baseEntry, signatureEntry, checksumEntries) {
  return Object.freeze({
    bundlePath: baseEntry.path,
    bytes: baseEntry.bytes.length,
    checksums: Object.fromEntries(CHECKSUM_ALGORITHMS.map(({ extension, nodeName }) => {
      const entry = checksumEntries.get(extension);
      return [extension, Object.freeze({
        algorithm: extension.toUpperCase(),
        bundlePath: entry.path,
        bytes: entry.bytes.length,
        sha256: sha256(entry.bytes),
        value: digest(nodeName, baseEntry.bytes),
      })];
    })),
    sha256: sha256(baseEntry.bytes),
    signature: Object.freeze({
      bundlePath: signatureEntry.path,
      bytes: signatureEntry.bytes.length,
      sha256: sha256(signatureEntry.bytes),
    }),
    sourceFileName: source.specification.evidenceName,
  });
}

export function preparePromotion({
  candidateCommit = null,
  artifactPaths,
  signingFingerprint,
  gpgPath,
  outputDirectory,
}) {
  if (candidateCommit !== null && !COMMIT_PATTERN.test(candidateCommit))
    fail('Optional candidate commit must be a full lowercase hexadecimal commit SHA');
  requireTrimmedString(signingFingerprint, 'Signing fingerprint');
  const fingerprint = signingFingerprint.toUpperCase();
  if (!FINGERPRINT_PATTERN.test(fingerprint))
    fail('Signing fingerprint must be a full 40- or 64-character hexadecimal fingerprint');
  const signer = validateSignerPath(gpgPath);
  const promotionTool = observedPromotionTools();
  const { artifacts: sources, layout } = loadCandidateArtifacts(artifactPaths);

  const output = resolve(outputDirectory);
  const outputParent = dirname(output);
  mkdirSync(outputParent, { recursive: true });
  if (!statSync(outputParent).isDirectory())
    fail(`Promotion output parent is not a directory: ${outputParent}`);

  try {
    mkdirSync(output, { mode: 0o700 });
  } catch {
    fail(`Refusing to overwrite or merge promotion output directory: ${output}`);
  }

  let temporary;
  let completed = false;
  try {
    temporary = mkdtempSync(join(output, '.incomplete-'));
    const stageRoot = join(temporary, 'stage');
    const entries = [];
    const records = {};

    for (const [key, source] of Object.entries(sources)) {
      const basePath = `${layout.directory}/${source.specification.bundleName}`;
      const stagedArtifact = join(stageRoot, ...basePath.split('/'));
      writeNewFile(stagedArtifact, source.bytes);
      const baseEntry = Object.freeze({ path: basePath, bytes: source.bytes });
      entries.push(baseEntry);

      const signaturePath = `${basePath}.asc`;
      const stagedSignature = join(stageRoot, ...signaturePath.split('/'));
      const signatureBytes = signAndVerify(
        signer,
        fingerprint,
        stagedArtifact,
        stagedSignature,
        sha256(source.bytes),
      );
      const signatureEntry = Object.freeze({ path: signaturePath, bytes: signatureBytes });
      entries.push(signatureEntry);

      const checksumEntries = new Map();
      for (const { extension, nodeName } of CHECKSUM_ALGORITHMS) {
        const checksumPath = `${basePath}.${extension}`;
        const checksumBytes = Buffer.from(`${digest(nodeName, source.bytes)}\n`, 'ascii');
        const checksumEntry = Object.freeze({ path: checksumPath, bytes: checksumBytes });
        checksumEntries.set(extension, checksumEntry);
        entries.push(checksumEntry);
      }

      records[key] = preparationArtifactRecord(
        key,
        source,
        baseEntry,
        signatureEntry,
        checksumEntries,
      );
    }

    const bundleBytes = createDeterministicZip(entries);
    if (bundleBytes.length > MAX_BUNDLE_BYTES)
      fail('Central bundle exceeds the 1 GiB Portal limit');
    const parsedEntries = readDeterministicZip(bundleBytes);
    const bundlePath = join(temporary, layout.bundleName);
    writeNewFile(bundlePath, bundleBytes);

    const preparation = Object.freeze({
      artifacts: records,
      bundle: Object.freeze({
        bytes: bundleBytes.length,
        entries: parsedEntries.map(entryEvidence),
        fileName: layout.bundleName,
        sha256: sha256(bundleBytes),
      }),
      candidateCommit,
      centralPolicy: Object.freeze({
        publishEndpointInvoked: false,
        publishingType: 'USER_MANAGED',
        uploadUrl: CENTRAL_UPLOAD_URL,
      }),
      coordinates: layout.coordinates,
      formatVersion: 2,
      mode: 'OFFLINE_PREPARE',
      promotionTool,
      signing: Object.freeze({
        fingerprint,
        format: 'OPENPGP_DETACHED_ASCII_ARMOR',
      }),
    });

    writeCanonicalJson(join(temporary, PREPARATION_NAME), preparation);
    rmSync(stageRoot, { force: true, recursive: true });
    renameSync(bundlePath, join(output, layout.bundleName));
    renameSync(join(temporary, PREPARATION_NAME), join(output, PREPARATION_NAME));
    rmSync(temporary, { force: true, recursive: true });
    completed = true;
    return Object.freeze({
      bundlePath: join(output, layout.bundleName),
      preparation,
      preparationPath: join(output, PREPARATION_NAME),
    });
  } finally {
    if (!completed)
      rmSync(output, { force: true, recursive: true });
  }
}

function validateEntryEvidence(value, expected, description) {
  requireExactKeys(value, ['bytes', 'path', 'sha256'], description);
  requirePositiveSafeInteger(value.bytes, `${description} byte count`);
  if (value.path !== expected.path || value.bytes !== expected.bytes.length
      || value.sha256 !== sha256(expected.bytes)) {
    fail(`${description} does not match the Central bundle`);
  }
}

export function validatePreparationRecord(value, bundleBytes) {
  requireExactKeys(
    value,
    [
      'artifacts',
      'bundle',
      'candidateCommit',
      'centralPolicy',
      'coordinates',
      'formatVersion',
      'mode',
      'promotionTool',
      'signing',
      ...(value?.formatVersion === 1 ? ['releaseValidationEvidence', 'reviewedReleaseManifest'] : []),
    ],
    'promotion preparation',
  );
  if (![1, 2].includes(value.formatVersion) || value.mode !== 'OFFLINE_PREPARE'
      || (value.candidateCommit !== null && !COMMIT_PATTERN.test(value.candidateCommit))) {
    fail('Promotion preparation identity is invalid');
  }
  const layout = requireCoordinates(value.coordinates, 'promotion preparation coordinates');
  const toolFiles = { helper: 'release-promotion.mjs', wrapper: 'promote-release-candidate.sh' };
  // Preparations written before the validator was shared record only the helper and wrapper.
  if (Object.hasOwn(value.promotionTool ?? {}, 'artifacts'))
    toolFiles.artifacts = 'soklet-artifact.mjs';
  requireExactKeys(value.promotionTool, Object.keys(toolFiles), 'promotion tool');
  for (const [name, tool] of Object.entries(value.promotionTool)) {
    requireExactKeys(tool, ['bytes', 'fileName', 'sha256'], `promotion tool ${name}`);
    requirePositiveSafeInteger(tool.bytes, `promotion tool ${name} byte count`);
    if (tool.fileName !== toolFiles[name] || !SHA256_PATTERN.test(tool.sha256))
      fail(`Promotion tool ${name} identity is invalid`);
  }
  requireExactKeys(
    value.centralPolicy,
    ['publishEndpointInvoked', 'publishingType', 'uploadUrl'],
    'promotion preparation Central policy',
  );
  if (value.centralPolicy.publishEndpointInvoked !== false
      || value.centralPolicy.publishingType !== 'USER_MANAGED'
      || value.centralPolicy.uploadUrl !== CENTRAL_UPLOAD_URL) {
    fail('Promotion preparation does not enforce USER_MANAGED Central validation');
  }
  requireExactKeys(value.signing, ['fingerprint', 'format'], 'promotion preparation signing');
  if (!FINGERPRINT_PATTERN.test(value.signing.fingerprint)
      || value.signing.format !== 'OPENPGP_DETACHED_ASCII_ARMOR') {
    fail('Promotion preparation signing identity is invalid');
  }
  // Older preparations retain these historical references as provenance only.
  // Neither their contents nor a current release manifest is needed to use the bundle.
  if (value.formatVersion === 1) {
    for (const key of ['releaseValidationEvidence', 'reviewedReleaseManifest']) {
      const reference = value[key];
      requireExactKeys(reference, ['bytes', 'fileName', 'sha256'], `legacy ${key} reference`);
      requirePositiveSafeInteger(reference.bytes, `legacy ${key} byte count`);
      requireTrimmedString(reference.fileName, `legacy ${key} file name`);
      if (basename(reference.fileName) !== reference.fileName || !SHA256_PATTERN.test(reference.sha256))
        fail(`Legacy ${key} identity is invalid`);
    }
  }

  requireExactKeys(value.bundle, ['bytes', 'entries', 'fileName', 'sha256'], 'promotion bundle');
  if (value.bundle.fileName !== layout.bundleName)
    fail('Promotion preparation bundle name does not match its coordinates');
  if (value.bundle.bytes !== bundleBytes.length
      || value.bundle.sha256 !== sha256(bundleBytes) || bundleBytes.length > MAX_BUNDLE_BYTES) {
    fail('Promotion preparation bundle identity does not match the supplied bundle');
  }
  const parsedEntries = readDeterministicZip(bundleBytes);
  if (!Array.isArray(value.bundle.entries) || value.bundle.entries.length !== parsedEntries.length)
    fail('Promotion preparation bundle entry evidence is incomplete');
  for (const [index, entry] of parsedEntries.entries())
    validateEntryEvidence(value.bundle.entries[index], entry, `promotion bundle entry ${index}`);

  requireExactKeys(
    value.artifacts,
    ['javadocJar', 'mainJar', 'pom', 'sourcesJar'],
    'promotion artifacts',
  );
  const entryMap = new Map(parsedEntries.map((entry) => [entry.path, entry.bytes]));
  const consumed = new Set();
  let candidatePom;
  for (const [key, specification] of Object.entries(layout.artifacts)) {
    const artifact = value.artifacts[key];
    requireExactKeys(
      artifact,
      ['bundlePath', 'bytes', 'checksums', 'sha256', 'signature', 'sourceFileName'],
      `promotion ${key}`,
    );
    const expectedBasePath = `${layout.directory}/${specification.bundleName}`;
    if (artifact.bundlePath !== expectedBasePath
        || artifact.sourceFileName !== specification.evidenceName) {
      fail(`Promotion ${key} names are invalid`);
    }
    const baseBytes = entryMap.get(artifact.bundlePath);
    if (baseBytes === undefined || artifact.bytes !== baseBytes.length
        || artifact.sha256 !== sha256(baseBytes)) {
      fail(`Promotion ${key} bytes do not match the Central bundle`);
    }
    if (key === 'pom') {
      if (sokletPomVersion(baseBytes) !== layout.coordinates.version)
        fail('Bundled POM coordinates do not match the preparation');
      candidatePom = baseBytes;
    } else if (key === 'sourcesJar' || key === 'javadocJar') {
      // Older preparation tools could sign a classifier copied from another release.
      verifySokletClassifier(baseBytes, key, candidatePom);
    }
    consumed.add(artifact.bundlePath);

    requireExactKeys(artifact.signature, ['bundlePath', 'bytes', 'sha256'], `promotion ${key} signature`);
    if (artifact.signature.bundlePath !== `${artifact.bundlePath}.asc`)
      fail(`Promotion ${key} signature name is invalid`);
    const signatureBytes = entryMap.get(artifact.signature.bundlePath);
    if (signatureBytes === undefined || artifact.signature.bytes !== signatureBytes.length
        || artifact.signature.sha256 !== sha256(signatureBytes)) {
      fail(`Promotion ${key} signature does not match the Central bundle`);
    }
    requireArmoredSignature(signatureBytes, `Promotion ${key} signature`);
    consumed.add(artifact.signature.bundlePath);

    requireExactKeys(
      artifact.checksums,
      ['md5', 'sha1', 'sha256', 'sha512'],
      `promotion ${key} checksums`,
    );
    for (const { extension, nodeName } of CHECKSUM_ALGORITHMS) {
      const checksum = artifact.checksums[extension];
      requireExactKeys(
        checksum,
        ['algorithm', 'bundlePath', 'bytes', 'sha256', 'value'],
        `promotion ${key} ${extension} checksum`,
      );
      const expectedValue = digest(nodeName, baseBytes);
      const expectedPath = `${artifact.bundlePath}.${extension}`;
      const checksumBytes = entryMap.get(expectedPath);
      if (checksum.algorithm !== extension.toUpperCase() || checksum.bundlePath !== expectedPath
          || checksum.value !== expectedValue || checksumBytes === undefined
          || checksum.bytes !== checksumBytes.length || checksum.sha256 !== sha256(checksumBytes)
          || checksumBytes.compare(Buffer.from(`${expectedValue}\n`, 'ascii')) !== 0) {
        fail(`Promotion ${key} ${extension} checksum does not match the base artifact`);
      }
      consumed.add(expectedPath);
    }
  }
  if (consumed.size !== parsedEntries.length
      || parsedEntries.some((entry) => !consumed.has(entry.path))) {
    fail('Central bundle contains files outside the four artifacts, signatures, and checksums');
  }

  return value;
}

function readPreparation(preparationPath, preparationSha256, bundlePath) {
  const preparationFile = parseCanonicalJson(
    preparationPath,
    preparationSha256,
    'promotion preparation',
  );
  const bundleFile = readRegularFile(bundlePath, 'Central bundle');
  validatePreparationRecord(preparationFile.value, bundleFile.bytes);
  if (basename(bundleFile.absolutePath) !== preparationFile.value.bundle.fileName)
    fail(`Central bundle file name must be exactly ${preparationFile.value.bundle.fileName}`);
  return Object.freeze({ preparationFile, bundleFile });
}

function requireBoundedSeconds(value, minimum, maximum, description) {
  if (!Number.isInteger(value) || value < minimum || value > maximum)
    fail(`${description} must be an integer from ${minimum} through ${maximum}`);
}

function createMultipartBody(bundleName, bundleBytes) {
  const bundleHash = sha256(bundleBytes);
  let boundaryCounter = 0;
  let boundary;
  do {
    boundary = `soklet-${bundleHash.slice(0, 32)}-${boundaryCounter}`;
    boundaryCounter += 1;
  } while (bundleBytes.subarray(0, boundary.length + 2)
      .compare(Buffer.from(`--${boundary}`, 'ascii')) === 0
    || bundleBytes.includes(Buffer.from(`\r\n--${boundary}`, 'ascii')));
  const prefix = Buffer.from(
    `--${boundary}\r\n`
      + `Content-Disposition: form-data; name="bundle"; filename="${bundleName}"\r\n`
      + 'Content-Type: application/octet-stream\r\n\r\n',
    'ascii',
  );
  const suffix = Buffer.from(`\r\n--${boundary}--\r\n`, 'ascii');
  return Object.freeze({
    body: Buffer.concat([prefix, bundleBytes, suffix]),
    contentType: `multipart/form-data; boundary=${boundary}`,
  });
}

async function boundedResponseBytes(response, maximum) {
  const declared = response.headers.get('content-length');
  if (declared !== null && (!/^(?:0|[1-9][0-9]*)$/.test(declared)
      || Number(declared) > maximum)) {
    fail('Central response exceeds its allowed size');
  }

  if (response.body === null)
    return Buffer.alloc(0);
  const reader = response.body.getReader();
  const chunks = [];
  let length = 0;
  while (true) {
    const { done, value } = await reader.read();
    if (done)
      break;
    length += value.length;
    if (length > maximum) {
      await reader.cancel();
      fail('Central response exceeds its allowed size');
    }
    chunks.push(Buffer.from(value));
  }
  return Buffer.concat(chunks, length);
}

export async function centralTransport(request, releaseVersion) {
  const allowedUpload = request?.method === 'POST' && request.url === CENTRAL_UPLOAD_URL;
  const allowedStatus = request?.method === 'POST'
    && typeof request.url === 'string'
    && request.url.startsWith(CENTRAL_STATUS_BASE_URL)
    && UUID_PATTERN.test(request.url.slice(CENTRAL_STATUS_BASE_URL.length));
  const allowedArtifact = request?.method === 'GET' && releaseVersion !== undefined
    && Object.values(releaseLayout(releaseVersion).artifacts).some(file => file.url === request.url);
  if (!allowedUpload && !allowedStatus && !allowedArtifact)
    fail('Central transport refused a URL or method outside the promotion allowlist');

  let response;
  try {
    response = await fetch(request.url, {
      body: request.body,
      headers: request.headers,
      method: request.method,
      redirect: 'error',
      signal: AbortSignal.timeout(request.timeoutMilliseconds),
    });
  } catch {
    fail('Central request failed');
  }
  return Object.freeze({
    body: await boundedResponseBytes(response, request.maximumResponseBytes),
    status: response.status,
  });
}

function requireTransportResponse(response) {
  if (response === null || typeof response !== 'object'
      || !Number.isInteger(response.status) || !Buffer.isBuffer(response.body)) {
    fail('Central transport returned an invalid response');
  }
  return response;
}

function parseStatusResponse(response, deploymentId) {
  if (response.status !== 200)
    fail('Central status request did not return HTTP 200');
  if (response.body.length === 0 || response.body.length > MAX_RESPONSE_BYTES)
    fail('Central status response size is invalid');

  const text = response.body.toString('utf8');
  if (Buffer.from(text, 'utf8').compare(response.body) !== 0)
    fail('Central status response is not UTF-8');

  let value;
  try {
    value = JSON.parse(text);
  } catch {
    fail('Central status response is not valid JSON');
  }
  if (value === null || typeof value !== 'object' || Array.isArray(value)
      || value.deploymentId !== deploymentId || typeof value.deploymentState !== 'string') {
    fail('Central status response does not identify the expected deployment');
  }
  return value.deploymentState;
}

async function requestWithinDeadline(transport, request, deadline, now) {
  const remaining = deadline - now();
  if (remaining <= 0)
    fail('Central operation timed out');
  return requireTransportResponse(await transport({
    ...request,
    timeoutMilliseconds: Math.max(1, Math.ceil(Math.min(30_000, remaining))),
  }));
}

async function pollDeployment({
  authorization,
  deploymentId,
  deadline,
  now,
  pollIntervalMilliseconds,
  sleep,
  terminalStates,
  transientStates,
  transport,
}) {
  const statusUrl = `${CENTRAL_STATUS_BASE_URL}${encodeURIComponent(deploymentId)}`;
  while (true) {
    const response = await requestWithinDeadline(
      transport,
      {
        body: undefined,
        headers: Object.freeze({
          Accept: 'application/json',
          Authorization: authorization,
        }),
        maximumResponseBytes: MAX_RESPONSE_BYTES,
        method: 'POST',
        url: statusUrl,
      },
      deadline,
      now,
    );
    const state = parseStatusResponse(response, deploymentId);
    if (terminalStates.has(state))
      return Object.freeze({ state, statusUrl });
    if (!transientStates.has(state))
      fail('Central returned a disallowed deployment state');

    const remaining = deadline - now();
    if (remaining <= 0)
      fail('Central operation timed out');
    await sleep(Math.min(pollIntervalMilliseconds, remaining));
  }
}

function preparationReference(file, sha) {
  return Object.freeze({
    bytes: file.bytes.length,
    fileName: basename(file.absolutePath),
    sha256: sha,
  });
}

function deploymentEvidenceRecord({
  preparationFile,
  preparationSha256,
  bundleFile,
  deploymentId,
  state,
  mode,
}) {
  return Object.freeze({
    bundle: Object.freeze({
      bytes: bundleFile.bytes.length,
      fileName: preparationFile.value.bundle.fileName,
      sha256: sha256(bundleFile.bytes),
    }),
    candidateCommit: preparationFile.value.candidateCommit,
    central: Object.freeze({
      deploymentId,
      publishEndpointInvoked: false,
      publishingType: 'USER_MANAGED',
      state,
      statusUrl: `${CENTRAL_STATUS_BASE_URL}${deploymentId}`,
      uploadUrl: CENTRAL_UPLOAD_URL,
    }),
    coordinates: preparationFile.value.coordinates,
    formatVersion: 1,
    mode,
    preparation: preparationReference(preparationFile, preparationSha256),
  });
}

export async function uploadUserManaged({
  preparationPath,
  preparationSha256,
  bundlePath,
  authorization,
  timeoutSeconds,
  pollIntervalSeconds,
  transport = centralTransport,
  now = () => performance.now(),
  sleep = (milliseconds) => new Promise((resolvePromise) => setTimeout(resolvePromise, milliseconds)),
  onAccepted,
}) {
  if (typeof authorization !== 'string' || !authorization.startsWith('Bearer '))
    fail('Central authorization is missing');
  requireBoundedSeconds(timeoutSeconds, 1, 3600, 'Central timeout');
  requireBoundedSeconds(pollIntervalSeconds, 1, 60, 'Central poll interval');
  if (typeof onAccepted !== 'function')
    fail('Central upload requires a durable accepted-deployment journal callback');
  const { preparationFile, bundleFile } = readPreparation(
    preparationPath,
    preparationSha256,
    bundlePath,
  );
  const deadline = now() + timeoutSeconds * 1000;
  const multipart = createMultipartBody(preparationFile.value.bundle.fileName, bundleFile.bytes);
  const upload = await requestWithinDeadline(
    transport,
    {
      body: multipart.body,
      headers: Object.freeze({
        Accept: 'text/plain',
        Authorization: authorization,
        'Content-Length': String(multipart.body.length),
        'Content-Type': multipart.contentType,
      }),
      maximumResponseBytes: MAX_RESPONSE_BYTES,
      method: 'POST',
      url: CENTRAL_UPLOAD_URL,
    },
    deadline,
    now,
  );
  if (upload.status !== 201)
    fail('Central USER_MANAGED upload did not return HTTP 201');
  const uploadText = upload.body.toString('utf8');
  if (Buffer.from(uploadText, 'utf8').compare(upload.body) !== 0)
    fail('Central USER_MANAGED upload response is not UTF-8');
  const deploymentId = uploadText.endsWith('\r\n')
    ? uploadText.slice(0, -2)
    : uploadText.endsWith('\n')
      ? uploadText.slice(0, -1)
      : uploadText;
  if (!UUID_PATTERN.test(deploymentId))
    fail('Central USER_MANAGED upload did not return a deployment UUID');

  const accepted = deploymentEvidenceRecord({
    bundleFile,
    deploymentId,
    mode: 'CENTRAL_USER_MANAGED_ACCEPTED',
    preparationFile,
    preparationSha256,
    state: 'ACCEPTED',
  });
  await onAccepted(accepted);

  const terminal = await pollDeployment({
    authorization,
    deadline,
    deploymentId,
    now,
    pollIntervalMilliseconds: pollIntervalSeconds * 1000,
    sleep,
    terminalStates: new Set(['VALIDATED', 'FAILED']),
    transientStates: new Set(['PENDING', 'VALIDATING']),
    transport,
  });
  return deploymentEvidenceRecord({
    bundleFile,
    deploymentId,
    mode: 'CENTRAL_USER_MANAGED_UPLOAD',
    preparationFile,
    preparationSha256,
    state: terminal.state,
  });
}

function validateDeploymentEvidence(
  value,
  preparationFile,
  preparationSha256,
  bundleFile,
  { description, mode, states },
) {
  requireExactKeys(
    value,
    ['bundle', 'candidateCommit', 'central', 'coordinates', 'formatVersion', 'mode', 'preparation'],
    description,
  );
  if (value.formatVersion !== 1 || value.mode !== mode
      || value.candidateCommit !== preparationFile.value.candidateCommit) {
    fail(`${description} identity is invalid`);
  }
  requireCoordinates(value.coordinates, `${description} coordinates`, preparationFile.value.coordinates.version);
  requireExactKeys(value.bundle, ['bytes', 'fileName', 'sha256'], `${description} bundle`);
  if (value.bundle.fileName !== preparationFile.value.bundle.fileName || value.bundle.bytes !== bundleFile.bytes.length
      || value.bundle.sha256 !== sha256(bundleFile.bytes)) {
    fail(`${description} bundle identity is invalid`);
  }
  requireExactKeys(value.preparation, ['bytes', 'fileName', 'sha256'], `${description} preparation`);
  const expectedPreparation = preparationReference(preparationFile, preparationSha256);
  if (JSON.stringify(value.preparation) !== JSON.stringify(expectedPreparation))
    fail(`${description} does not identify the supplied preparation`);
  requireExactKeys(
    value.central,
    [
      'deploymentId',
      'publishEndpointInvoked',
      'publishingType',
      'state',
      'statusUrl',
      'uploadUrl',
    ],
    `${description} deployment`,
  );
  if (!UUID_PATTERN.test(value.central.deploymentId)
      || value.central.publishEndpointInvoked !== false
      || value.central.publishingType !== 'USER_MANAGED'
      || !states.has(value.central.state)
      || value.central.statusUrl !== `${CENTRAL_STATUS_BASE_URL}${value.central.deploymentId}`
      || value.central.uploadUrl !== CENTRAL_UPLOAD_URL) {
    fail(`${description} deployment identity is invalid`);
  }
  return value;
}

function validateUploadEvidence(value, preparationFile, preparationSha256, bundleFile) {
  return validateDeploymentEvidence(
    value,
    preparationFile,
    preparationSha256,
    bundleFile,
    {
      description: 'Central upload evidence',
      mode: 'CENTRAL_USER_MANAGED_UPLOAD',
      states: new Set(['VALIDATED', 'FAILED']),
    },
  );
}

function validateAcceptedEvidence(value, preparationFile, preparationSha256, bundleFile) {
  return validateDeploymentEvidence(
    value,
    preparationFile,
    preparationSha256,
    bundleFile,
    {
      description: 'Central accepted-deployment evidence',
      mode: 'CENTRAL_USER_MANAGED_ACCEPTED',
      states: new Set(['ACCEPTED']),
    },
  );
}

export async function resumeUserManagedStatus({
  preparationPath,
  preparationSha256,
  bundlePath,
  acceptedEvidencePath,
  acceptedEvidenceSha256,
  authorization,
  timeoutSeconds,
  pollIntervalSeconds,
  transport = centralTransport,
  now = () => performance.now(),
  sleep = (milliseconds) => new Promise((resolvePromise) => setTimeout(resolvePromise, milliseconds)),
}) {
  if (typeof authorization !== 'string' || !authorization.startsWith('Bearer '))
    fail('Central authorization is missing');
  requireBoundedSeconds(timeoutSeconds, 1, 3600, 'Central timeout');
  requireBoundedSeconds(pollIntervalSeconds, 1, 60, 'Central poll interval');
  const { preparationFile, bundleFile } = readPreparation(
    preparationPath,
    preparationSha256,
    bundlePath,
  );
  const acceptedFile = parseCanonicalJson(
    acceptedEvidencePath,
    acceptedEvidenceSha256,
    'Central accepted-deployment evidence',
  );
  const accepted = validateAcceptedEvidence(
    acceptedFile.value,
    preparationFile,
    preparationSha256,
    bundleFile,
  );
  const deadline = now() + timeoutSeconds * 1000;
  const terminal = await pollDeployment({
    authorization,
    deadline,
    deploymentId: accepted.central.deploymentId,
    now,
    pollIntervalMilliseconds: pollIntervalSeconds * 1000,
    sleep,
    terminalStates: new Set(['VALIDATED', 'FAILED']),
    transientStates: new Set(['PENDING', 'VALIDATING']),
    transport,
  });
  return deploymentEvidenceRecord({
    bundleFile,
    deploymentId: accepted.central.deploymentId,
    mode: 'CENTRAL_USER_MANAGED_UPLOAD',
    preparationFile,
    preparationSha256,
    state: terminal.state,
  });
}

export async function recordUserManagedUpload({
  acceptedOutputPath,
  outputPath,
  afterAccepted = async () => {},
  ...uploadOptions
}) {
  if (resolve(acceptedOutputPath) === resolve(outputPath))
    fail('Accepted and terminal Central evidence paths must be distinct');

  let acceptedReservation;
  let terminalReservation;
  try {
    acceptedReservation = reserveEvidenceFile(
      acceptedOutputPath,
      'Central accepted-deployment evidence output',
    );
    terminalReservation = reserveEvidenceFile(outputPath, 'Central terminal evidence output');
    const terminal = await uploadUserManaged({
      ...uploadOptions,
      onAccepted: async (accepted) => {
        commitReservedEvidence(acceptedReservation, accepted);
        await afterAccepted(accepted, acceptedReservation.absolutePath);
      },
    });
    commitReservedEvidence(terminalReservation, terminal);
    return Object.freeze({
      acceptedPath: acceptedReservation.absolutePath,
      record: terminal,
      outputPath: terminalReservation.absolutePath,
    });
  } finally {
    if (!acceptedReservation?.committed)
      abandonEvidenceReservation(acceptedReservation);
    if (!terminalReservation?.committed)
      abandonEvidenceReservation(terminalReservation);
  }
}

export async function recordUserManagedStatus({ outputPath, ...statusOptions }) {
  let reservation;
  try {
    reservation = reserveEvidenceFile(outputPath, 'Central terminal evidence output');
    const terminal = await resumeUserManagedStatus(statusOptions);
    commitReservedEvidence(reservation, terminal);
    return Object.freeze({ record: terminal, outputPath: reservation.absolutePath });
  } finally {
    if (!reservation?.committed)
      abandonEvidenceReservation(reservation);
  }
}

async function downloadPublishedArtifact({
  deadline,
  expected,
  now,
  pollIntervalMilliseconds,
  sleep,
  specification,
  transport,
}) {
  const url = specification.url;
  const transientStatuses = new Set([404, 408, 425, 429, 500, 502, 503, 504]);
  while (true) {
    const response = await requestWithinDeadline(
      transport,
      {
        body: undefined,
        headers: Object.freeze({ Accept: 'application/octet-stream' }),
        maximumResponseBytes: Math.max(MAX_RESPONSE_BYTES, expected.bytes + 1),
        method: 'GET',
        url,
      },
      deadline,
      now,
    );
    if (response.status === 200) {
      if (response.body.length !== expected.bytes || sha256(response.body) !== expected.sha256)
        fail(`Published Central artifact does not match candidate evidence: ${specification.bundleName}`);
      return Object.freeze({
        bytes: response.body.length,
        fileName: specification.bundleName,
        sha256: sha256(response.body),
        url,
      });
    }
    if (!transientStatuses.has(response.status))
      fail(`Published Central artifact request failed: ${specification.bundleName}`);
    const remaining = deadline - now();
    if (remaining <= 0)
      fail('Central operation timed out');
    await sleep(Math.min(pollIntervalMilliseconds, remaining));
  }
}

export async function verifyPublished({
  preparationPath,
  preparationSha256,
  bundlePath,
  uploadEvidencePath,
  uploadEvidenceSha256,
  authorization,
  timeoutSeconds,
  pollIntervalSeconds,
  transport,
  now = () => performance.now(),
  sleep = (milliseconds) => new Promise((resolvePromise) => setTimeout(resolvePromise, milliseconds)),
}) {
  if (typeof authorization !== 'string' || !authorization.startsWith('Bearer '))
    fail('Central authorization is missing');
  requireBoundedSeconds(timeoutSeconds, 1, 3600, 'Central timeout');
  requireBoundedSeconds(pollIntervalSeconds, 1, 60, 'Central poll interval');
  const { preparationFile, bundleFile } = readPreparation(
    preparationPath,
    preparationSha256,
    bundlePath,
  );
  const layout = releaseLayout(preparationFile.value.coordinates.version);
  transport ??= request => centralTransport(request, layout.coordinates.version);
  const uploadFile = parseCanonicalJson(
    uploadEvidencePath,
    uploadEvidenceSha256,
    'Central upload evidence',
  );
  const upload = validateUploadEvidence(
    uploadFile.value,
    preparationFile,
    preparationSha256,
    bundleFile,
  );
  if (upload.central.state !== 'VALIDATED')
    fail('Only a recorded VALIDATED deployment can be checked for publication');

  const deadline = now() + timeoutSeconds * 1000;
  const terminal = await pollDeployment({
    authorization,
    deadline,
    deploymentId: upload.central.deploymentId,
    now,
    pollIntervalMilliseconds: pollIntervalSeconds * 1000,
    sleep,
    terminalStates: new Set(['PUBLISHED']),
    transientStates: new Set(['VALIDATED', 'PUBLISHING']),
    transport,
  });

  const artifacts = {};
  for (const [key, specification] of Object.entries(layout.artifacts)) {
    const expected = preparationFile.value.artifacts[key];
    artifacts[key] = await downloadPublishedArtifact({
      deadline,
      expected,
      now,
      pollIntervalMilliseconds: pollIntervalSeconds * 1000,
      sleep,
      specification,
      transport,
    });
  }

  return Object.freeze({
    artifacts,
    candidateCommit: preparationFile.value.candidateCommit,
    central: Object.freeze({
      deploymentId: upload.central.deploymentId,
      publishEndpointInvoked: false,
      state: terminal.state,
      statusUrl: terminal.statusUrl,
    }),
    coordinates: preparationFile.value.coordinates,
    formatVersion: 1,
    mode: 'CENTRAL_PUBLISHED_VERIFICATION',
    preparation: preparationReference(preparationFile, preparationSha256),
    uploadEvidence: preparationReference(uploadFile, uploadEvidenceSha256),
  });
}

function loadAuthorization() {
  const tokenPath = process.env.SOKLET_CENTRAL_TOKEN_FILE;
  if (typeof tokenPath !== 'string' || tokenPath === '')
    fail('SOKLET_CENTRAL_TOKEN_FILE must identify a private token file');
  const tokenFile = readRegularFile(tokenPath, 'Central token file');
  if ((tokenFile.mode & 0o077) !== 0)
    fail('Central token file must not grant group or other permissions');
  if (typeof process.getuid === 'function' && tokenFile.uid !== process.getuid())
    fail('Central token file must be owned by the current user');
  const tokenText = tokenFile.bytes.toString('utf8');
  if (Buffer.from(tokenText, 'utf8').compare(tokenFile.bytes) !== 0)
    fail('Central token file must be UTF-8');
  const token = tokenText.endsWith('\n') ? tokenText.slice(0, -1) : tokenText;
  if (tokenFile.bytes.length > 4096 || token.includes('\r') || token.includes('\n')
      || !TOKEN_PATTERN.test(token)
      || Buffer.from(token, 'base64').toString('base64') !== token) {
    fail('Central token file must contain one canonical base64 Publisher Portal token');
  }
  const decodedBytes = Buffer.from(token, 'base64');
  const decoded = decodedBytes.toString('utf8');
  const separator = decoded.indexOf(':');
  if (Buffer.from(decoded, 'utf8').compare(decodedBytes) !== 0
      || separator <= 0 || separator === decoded.length - 1
      || /[\u0000-\u001f\u007f]/.test(decoded))
    fail('Central token file does not contain a valid Publisher Portal user token');
  return `Bearer ${token}`;
}

function parseOptions(args, required, optional = {}) {
  const allowed = new Set([...required, ...Object.keys(optional)]);
  const values = {};
  for (let index = 0; index < args.length; index += 2) {
    const option = args[index];
    const value = args[index + 1];
    if (typeof option !== 'string' || !option.startsWith('--') || value === undefined)
      fail('Promotion options must be supplied as --name value pairs');
    const name = option.slice(2);
    if (!allowed.has(name))
      fail(`Unknown promotion option: --${name}`);
    if (Object.hasOwn(values, name))
      fail(`Duplicate promotion option: --${name}`);
    values[name] = value;
  }
  for (const name of required) {
    if (!Object.hasOwn(values, name))
      fail(`Missing required promotion option: --${name}`);
  }
  for (const [name, value] of Object.entries(optional)) {
    if (!Object.hasOwn(values, name))
      values[name] = value;
  }
  return values;
}

function parseSeconds(value, description) {
  if (!/^(?:0|[1-9][0-9]*)$/.test(value))
    fail(`${description} must be a base-10 integer`);
  return Number(value);
}

function requireNewOutputFile(path, defaultName) {
  const absolutePath = resolve(path ?? defaultName);
  if (existsSync(absolutePath))
    fail(`Refusing to overwrite promotion evidence: ${absolutePath}`);
  return absolutePath;
}

function usage() {
  console.error(
    'Usage:\n'
      + '  scripts/promote-release-candidate.sh prepare '
      + '--pom FILE --main-jar FILE --sources-jar FILE --javadoc-jar FILE '
      + '--signing-fingerprint HEX --gpg ABSOLUTE_PATH --output-directory DIRECTORY '
      + '[--candidate-commit HEX]\n'
      + '  SOKLET_CENTRAL_TOKEN_FILE=FILE scripts/promote-release-candidate.sh upload '
      + '--preparation FILE --preparation-sha256 HEX --bundle FILE '
      + '--accepted-output FILE --output FILE '
      + '[--timeout-seconds 900] [--poll-interval-seconds 5]\n'
      + '  SOKLET_CENTRAL_TOKEN_FILE=FILE scripts/promote-release-candidate.sh status '
      + '--preparation FILE --preparation-sha256 HEX --bundle FILE '
      + '--accepted-evidence FILE --accepted-evidence-sha256 HEX --output FILE '
      + '[--timeout-seconds 900] [--poll-interval-seconds 5]\n'
      + '  SOKLET_CENTRAL_TOKEN_FILE=FILE scripts/promote-release-candidate.sh verify-published '
      + '--preparation FILE --preparation-sha256 HEX --bundle FILE '
      + '--upload-evidence FILE --upload-evidence-sha256 HEX --output FILE '
      + '[--timeout-seconds 900] [--poll-interval-seconds 5]',
  );
}

async function main(args) {
  const command = args.shift();
  if (command === 'prepare') {
    const options = parseOptions(args, [
      'pom',
      'main-jar',
      'sources-jar',
      'javadoc-jar',
      'signing-fingerprint',
      'gpg',
      'output-directory',
    ], { 'candidate-commit': null });
    const result = preparePromotion({
      artifactPaths: {
        javadocJar: options['javadoc-jar'],
        mainJar: options['main-jar'],
        pom: options.pom,
        sourcesJar: options['sources-jar'],
      },
      candidateCommit: options['candidate-commit'],
      gpgPath: options.gpg,
      outputDirectory: options['output-directory'],
      signingFingerprint: options['signing-fingerprint'],
    });
    console.log(`Prepared offline Central bundle: ${result.bundlePath}`);
    console.log(`Preparation evidence: ${result.preparationPath}`);
    return;
  }

  if (command === 'upload') {
    const options = parseOptions(
      args,
      ['preparation', 'preparation-sha256', 'bundle', 'accepted-output', 'output'],
      { 'poll-interval-seconds': '5', 'timeout-seconds': '900' },
    );
    const result = await recordUserManagedUpload({
      acceptedOutputPath: options['accepted-output'],
      afterAccepted: async (accepted, acceptedPath) => {
        console.log(`Central accepted deployment ${accepted.central.deploymentId}.`);
        console.log(`Accepted-deployment evidence: ${acceptedPath}`);
        console.log(`Accepted-deployment evidence SHA-256: ${sha256(canonicalJsonBytes(accepted))}`);
      },
      authorization: loadAuthorization(),
      bundlePath: options.bundle,
      outputPath: options.output,
      pollIntervalSeconds: parseSeconds(options['poll-interval-seconds'], 'Poll interval'),
      preparationPath: options.preparation,
      preparationSha256: options['preparation-sha256'],
      timeoutSeconds: parseSeconds(options['timeout-seconds'], 'Timeout'),
    });
    console.log(`Central deployment ${result.record.central.deploymentId} reached ${result.record.central.state}.`);
    console.log(`Terminal upload evidence: ${result.outputPath}`);
    if (result.record.central.state === 'FAILED')
      fail('Central validation failed');
    return;
  }

  if (command === 'status') {
    const options = parseOptions(
      args,
      [
        'preparation',
        'preparation-sha256',
        'bundle',
        'accepted-evidence',
        'accepted-evidence-sha256',
        'output',
      ],
      { 'poll-interval-seconds': '5', 'timeout-seconds': '900' },
    );
    const result = await recordUserManagedStatus({
      acceptedEvidencePath: options['accepted-evidence'],
      acceptedEvidenceSha256: options['accepted-evidence-sha256'],
      authorization: loadAuthorization(),
      bundlePath: options.bundle,
      outputPath: options.output,
      pollIntervalSeconds: parseSeconds(options['poll-interval-seconds'], 'Poll interval'),
      preparationPath: options.preparation,
      preparationSha256: options['preparation-sha256'],
      timeoutSeconds: parseSeconds(options['timeout-seconds'], 'Timeout'),
    });
    console.log(`Central deployment ${result.record.central.deploymentId} reached ${result.record.central.state}.`);
    console.log(`Terminal status evidence: ${result.outputPath}`);
    if (result.record.central.state === 'FAILED')
      fail('Central validation failed');
    return;
  }

  if (command === 'verify-published') {
    const options = parseOptions(
      args,
      [
        'preparation',
        'preparation-sha256',
        'bundle',
        'upload-evidence',
        'upload-evidence-sha256',
        'output',
      ],
      { 'poll-interval-seconds': '5', 'timeout-seconds': '900' },
    );
    const output = requireNewOutputFile(options.output, PUBLISHED_EVIDENCE_NAME);
    const record = await verifyPublished({
      authorization: loadAuthorization(),
      bundlePath: options.bundle,
      pollIntervalSeconds: parseSeconds(options['poll-interval-seconds'], 'Poll interval'),
      preparationPath: options.preparation,
      preparationSha256: options['preparation-sha256'],
      timeoutSeconds: parseSeconds(options['timeout-seconds'], 'Timeout'),
      uploadEvidencePath: options['upload-evidence'],
      uploadEvidenceSha256: options['upload-evidence-sha256'],
    });
    writeCanonicalJson(output, record);
    console.log(`Verified four published artifacts for deployment ${record.central.deploymentId}.`);
    console.log(`Published evidence: ${output}`);
    return;
  }

  usage();
  process.exitCode = 64;
}

if (isMainModule(import.meta.url)) {
  main(process.argv.slice(2)).catch((error) => {
    console.error(`Promotion failed: ${error instanceof Error ? error.message : 'unknown error'}`);
    process.exitCode = 1;
  });
}
