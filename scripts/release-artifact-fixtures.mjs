import { createDeterministicZip } from './release-promotion.mjs';

export function fixturePom(version) {
  return Buffer.from('<?xml version="1.0" encoding="UTF-8"?>\n'
    + '<project><modelVersion>4.0.0</modelVersion><groupId>com.soklet</groupId>'
    + `<artifactId>soklet</artifactId><version>${version}</version><packaging>jar</packaging></project>\n`);
}

export function fixtureMainJar(version, { jdk = '21', marker = 'fixture' } = {}) {
  return createDeterministicZip([
    { path: 'META-INF/MANIFEST.MF', bytes: Buffer.from(`Manifest-Version: 1.0\r\nBuild-Jdk-Spec: ${jdk}\r\n\r\n`) },
    { path: 'META-INF/maven/com.soklet/soklet/pom.xml', bytes: fixturePom(version) },
    { path: 'META-INF/maven/com.soklet/soklet/pom.properties',
      bytes: Buffer.from(`artifactId=soklet\ngroupId=com.soklet\nversion=${version}\n`) },
    { path: 'com/soklet/Soklet.class', bytes: Buffer.from(marker) },
  ]);
}

export function fixtureClassifierJar(classifier, version) {
  if (classifier === 'sourcesJar') {
    return createDeterministicZip([
      { path: 'com/soklet/Soklet.java', bytes: Buffer.from('fixture') },
      { path: 'META-INF/maven/com.soklet/soklet/pom.xml', bytes: fixturePom(version) },
    ]);
  }
  if (classifier !== 'javadocJar') throw new Error(`Unknown classifier ${classifier}`);
  return createDeterministicZip([
    { path: 'com/soklet/Soklet.html', bytes: Buffer.from('fixture') },
    { path: 'index.html', bytes: Buffer.from(`<html><head><title>Overview (Soklet ${version} API)</title></head></html>`) },
  ]);
}
