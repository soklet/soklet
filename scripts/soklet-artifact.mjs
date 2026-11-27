import { existsSync, readFileSync, realpathSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { inflateRawSync } from 'node:zlib';

const ZIP_END_SIGNATURE = 0x06054b50;
const ZIP_CENTRAL_SIGNATURE = 0x02014b50;
const ZIP_LOCAL_SIGNATURE = 0x04034b50;

const versionPattern = /^[0-9]+(?:[.-][A-Za-z0-9]+)*$/u;
const embeddedPom = 'META-INF/maven/com.soklet/soklet/pom.xml';
const mavenProperties = 'META-INF/maven/com.soklet/soklet/pom.properties';
const manifest = 'META-INF/MANIFEST.MF';

function fail(message) {
  throw new Error(message);
}

export function requireSokletReleaseVersion(version) {
  if (typeof version !== 'string' || !versionPattern.test(version)
      || /(?:SNAPSHOT|-\d{8}\.\d{6}-\d+)$/iu.test(version))
    fail('A concrete, non-SNAPSHOT Soklet release version is required');
  return version;
}

// Soklet's standalone POM declares the coordinates directly before any plugins or dependencies.
export function sokletPomVersion(bytes) {
  const text = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
  if (text.includes('<!DOCTYPE'))
    fail('Candidate POM must not contain a document type declaration');
  const header = /^\s*(?:<\?xml\b[^?]*\?>\s*)?<project\b[^>]*>\s*<modelVersion>\s*4\.0\.0\s*<\/modelVersion>\s*<groupId>\s*com\.soklet\s*<\/groupId>\s*<artifactId>\s*soklet\s*<\/artifactId>\s*<version>\s*([^<\s]+)\s*<\/version>\s*<packaging>\s*jar\s*<\/packaging>/u;
  const version = header.exec(text.replace(/<!--[\s\S]*?-->/gu, ''))?.[1];
  if (!version || !versionPattern.test(version))
    fail('Candidate POM must declare direct com.soklet:soklet coordinates with a literal version and JAR packaging');
  return version;
}

function findEndOfCentralDirectory(bytes, fileName) {
  const minimumOffset = Math.max(0, bytes.length - 65_557);
  for (let offset = bytes.length - 22; offset >= minimumOffset; offset -= 1) {
    if (bytes.readUInt32LE(offset) !== ZIP_END_SIGNATURE)
      continue;
    const commentLength = bytes.readUInt16LE(offset + 20);
    if (offset + 22 + commentLength === bytes.length)
      return offset;
  }
  fail(`${fileName} is not a valid non-ZIP64 JAR: end record is missing`);
}

export function visitJarEntries(bytes, description, visit) {
  if (bytes.length < 22)
    fail(`${description} is too small to be valid`);

  let endOffset;
  try {
    endOffset = findEndOfCentralDirectory(bytes, description);
  } catch (error) {
    if (error instanceof RangeError)
      fail(`${description} is structurally invalid`);
    throw error;
  }

  const disk = bytes.readUInt16LE(endOffset + 4);
  const centralDisk = bytes.readUInt16LE(endOffset + 6);
  const diskEntries = bytes.readUInt16LE(endOffset + 8);
  const entryCount = bytes.readUInt16LE(endOffset + 10);
  const centralSize = bytes.readUInt32LE(endOffset + 12);
  const centralOffset = bytes.readUInt32LE(endOffset + 16);
  if (disk !== 0 || centralDisk !== 0 || diskEntries !== entryCount
      || entryCount === 0 || entryCount === 0xffff
      || centralSize === 0xffffffff || centralOffset === 0xffffffff
      || centralOffset + centralSize !== endOffset) {
    fail(`${description} has an unsupported or invalid central directory`);
  }

  let cursor = centralOffset;
  try {
    for (let index = 0; index < entryCount; index += 1) {
      if (cursor + 46 > endOffset || bytes.readUInt32LE(cursor) !== ZIP_CENTRAL_SIGNATURE)
        fail(`${description} has an invalid central entry`);
      const flags = bytes.readUInt16LE(cursor + 8);
      const method = bytes.readUInt16LE(cursor + 10);
      const compressedSize = bytes.readUInt32LE(cursor + 20);
      const nameLength = bytes.readUInt16LE(cursor + 28);
      const extraLength = bytes.readUInt16LE(cursor + 30);
      const commentLength = bytes.readUInt16LE(cursor + 32);
      const localOffset = bytes.readUInt32LE(cursor + 42);
      const nextCursor = cursor + 46 + nameLength + extraLength + commentLength;
      if ((flags & 0x0001) !== 0 || (method !== 0 && method !== 8)
          || nextCursor > endOffset || localOffset + 30 > centralOffset
          || bytes.readUInt32LE(localOffset) !== ZIP_LOCAL_SIGNATURE) {
        fail(`${description} has an invalid or unsupported entry`);
      }
      const localFlags = bytes.readUInt16LE(localOffset + 6);
      const localMethod = bytes.readUInt16LE(localOffset + 8);
      const localNameLength = bytes.readUInt16LE(localOffset + 26);
      const localExtraLength = bytes.readUInt16LE(localOffset + 28);
      const localDataOffset = localOffset + 30 + localNameLength + localExtraLength;
      const centralName = bytes.subarray(cursor + 46, cursor + 46 + nameLength);
      const localName = bytes.subarray(
        localOffset + 30,
        localOffset + 30 + localNameLength,
      );
      if (localFlags !== flags || localMethod !== method
          || !centralName.equals(localName)
          || localDataOffset + compressedSize > centralOffset) {
        fail(`${description} local entry does not match its central entry`);
      }
      visit(centralName.toString('utf8'), bytes.subarray(localDataOffset, localDataOffset + compressedSize),
        method, bytes.readUInt32LE(cursor + 24));
      cursor = nextCursor;
    }
  } catch (error) {
    if (error instanceof RangeError)
      fail(`${description} is structurally invalid`);
    throw error;
  }
  if (cursor !== endOffset)
    fail(`${description} central directory size is inconsistent`);
}

export function sokletJarVersion(bytes, { publishingBuild = false, expectedPom } = {}) {
  const metadata = new Map();
  let coreClasses = 0;
  visitJarEntries(bytes, 'Soklet main JAR', (name, compressed, method, size) => {
    if (name === 'com/soklet/Soklet.class')
      coreClasses++;
    const checkPom = name === embeddedPom && expectedPom !== undefined;
    if (name !== mavenProperties && name !== manifest && !checkPom)
      return;
    if (checkPom && size !== expectedPom.length)
      fail('Embedded Soklet main JAR POM does not match the selected POM bytes');
    const maxBytes = checkPom ? expectedPom.length : 65_536;
    if (metadata.has(name) || size > maxBytes)
      fail(`Soklet main JAR has duplicate or oversized ${name}`);
    const contents = method === 0 ? compressed : inflateRawSync(compressed, { maxOutputLength: maxBytes });
    if (contents.length !== size)
      fail(`Invalid size for ${name} in Soklet main JAR`);
    metadata.set(name, checkPom ? contents : contents.toString('utf8'));
  });
  if (coreClasses !== 1 || !metadata.has(manifest) || !metadata.has(mavenProperties))
    fail('Soklet main JAR must contain the core class, manifest, and Maven pom.properties');
  const properties = new Map();
  for (const line of metadata.get(mavenProperties).split(/\r?\n/u)) {
    if (line === '' || line.startsWith('#') || line.startsWith('!'))
      continue;
    const match = /^(artifactId|groupId|version)=(.+)$/u.exec(line);
    if (!match || properties.has(match[1]))
      fail('Invalid or duplicate Soklet main JAR Maven properties');
    properties.set(match[1], match[2]);
  }
  const version = properties.get('version');
  if (properties.get('groupId') !== 'com.soklet' || properties.get('artifactId') !== 'soklet'
      || !version || !versionPattern.test(version))
    fail('Invalid Maven coordinates in Soklet main JAR');
  if (expectedPom !== undefined && !metadata.get(embeddedPom)?.equals(expectedPom))
    fail('Embedded Soklet main JAR POM does not match the selected POM bytes');
  if (publishingBuild) {
    const mainSection = metadata.get(manifest).split(/\r?\n\r?\n/u, 1)[0].replace(/\r?\n /gu, '');
    const buildJdks = [...mainSection.matchAll(/^Build-Jdk-Spec: ([^\r\n]*)\r?$/gimu)];
    if (buildJdks.length !== 1 || buildJdks[0][1] !== '21')
      fail('Soklet publication requires a JDK 21 main JAR (Build-Jdk-Spec: 21)');
  }
  return version;
}

export function verifySokletClassifier(bytes, classifier, expectedPom) {
  const sources = classifier === 'sourcesJar';
  if (!sources && classifier !== 'javadocJar')
    fail(`Unknown Soklet classifier: ${classifier}`);
  const expectedEntry = sources ? 'com/soklet/Soklet.java' : 'com/soklet/Soklet.html';
  const metadataEntry = sources ? embeddedPom : 'index.html';
  // The generated overview is small. Only inflate the one entry that identifies the version.
  const maximumBytes = sources ? expectedPom.length : 1024 * 1024;
  let metadata;
  let matches = 0;
  visitJarEntries(bytes, `Candidate ${classifier} JAR`, (name, compressed, method, size) => {
    if (name === expectedEntry) {
      if (size === 0 || compressed.length === 0 || (method === 0 && compressed.length !== size))
        fail(`Candidate ${classifier} JAR has an empty or invalid ${expectedEntry}`);
      matches++;
    } else if (name === metadataEntry) {
      if (sources && size !== expectedPom.length)
        fail('Embedded Soklet sources JAR POM does not match the selected POM bytes');
      if (metadata !== undefined || size === 0 || size > maximumBytes)
        fail(`Candidate ${classifier} JAR has duplicate, empty or oversized ${metadataEntry}`);
      metadata = method === 0 ? compressed : inflateRawSync(compressed, { maxOutputLength: maximumBytes });
      if (metadata.length !== size)
        fail(`Invalid size for ${metadataEntry} in candidate ${classifier} JAR`);
    }
  });
  if (matches !== 1)
    fail(`Candidate ${classifier} JAR must contain ${expectedEntry}`);
  if (sources) {
    if (!metadata?.equals(expectedPom))
      fail('Embedded Soklet sources JAR POM does not match the selected POM bytes');
  } else {
    const version = sokletPomVersion(expectedPom);
    const head = /<head>([\s\S]*?)<\/head>/u.exec(metadata?.toString('utf8') ?? '')?.[1] ?? '';
    const titles = [...head.matchAll(/<title>([^<]*)<\/title>/gu)];
    if (titles.length !== 1 || titles[0][1] !== `Overview (Soklet ${version} API)`)
      fail(`Candidate Javadoc overview title must identify Soklet ${version} from the selected POM`);
  }
}

export function isMainModule(url) {
  const entry = process.argv[1];
  return Boolean(entry && existsSync(entry) && realpathSync(entry) === realpathSync(fileURLToPath(url)));
}

if (isMainModule(import.meta.url)) {
  try {
    console.log(sokletPomVersion(readFileSync(process.argv[2])));
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}
