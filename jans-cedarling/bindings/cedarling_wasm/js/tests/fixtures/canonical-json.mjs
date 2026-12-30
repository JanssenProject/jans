// Independent reference serializer for the JSON values in the TRACE tests.
export function canonicalJson(value) {
  const keys = new Set();
  JSON.stringify(value, (key, item) => {
    keys.add(key);
    return item;
  });
  return JSON.stringify(value, [...keys].sort());
}
