import { rolldown } from "rolldown";

for (const entry of ["main", "preload"]) {
  const bundle = await rolldown({
    input: `src/${entry}/${entry}.ts`,
    platform: "node",
    external: ["electron", "koffi"],
  });
  try {
    await bundle.write({ file: `dist-electron/${entry}.js`, format: "cjs", sourcemap: true });
  } finally {
    await bundle.close();
  }
}
