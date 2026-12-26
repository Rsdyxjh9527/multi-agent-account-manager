import { cpSync, existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";

const source = new URL("../src-tauri/icons/android/", import.meta.url);
const destination = new URL("../src-tauri/gen/android/app/src/main/res/", import.meta.url);
const configPath = new URL("../src-tauri/tauri.conf.json", import.meta.url);
const { productName } = JSON.parse(readFileSync(configPath, "utf8"));
const zhAppLabel = (productName || "叠号").replaceAll("&", "&amp;").replaceAll("<", "&lt;").replaceAll(">", "&gt;");
const enAppLabel = "Diehao";

cpSync(source, destination, { recursive: true });

const stringsPath = new URL("values/strings.xml", destination);
const strings = readFileSync(stringsPath, "utf8");
const replaceLabels = (xml, label) =>
  xml.replace(
    /(<string name="(?:app_name|main_activity_title)">)[^<]*(<\/string>)/g,
    (_match, openingTag, closingTag) => `${openingTag}"${label}"${closingTag}`,
  );

const defaultStrings = replaceLabels(strings, enAppLabel);
if (defaultStrings !== strings) {
  writeFileSync(stringsPath, defaultStrings);
}

const zhDir = new URL("values-zh/", destination);
mkdirSync(zhDir, { recursive: true });
const zhStringsPath = new URL("strings.xml", zhDir);
writeFileSync(zhStringsPath, replaceLabels(strings, zhAppLabel));

// MainActivity 默认是 Tauri 模板的 singleTask：点桌面图标时系统会把主页面
// 提到最前并关掉叠在上面的账号聊天页。改成 singleTop 后，点图标和从后台
// 进入一致，回到离开时的界面。只改 MainActivity，不动其他 activity。
const manifestPath = new URL("../src-tauri/gen/android/app/src/main/AndroidManifest.xml", import.meta.url);
if (existsSync(manifestPath)) {
  const manifest = readFileSync(manifestPath, "utf8");
  const isMainActivityTag = (tag) => /\.MainActivity"/.test(tag);
  const patched = manifest.replace(/<activity\b[^>]*>/g, (tag) =>
    isMainActivityTag(tag)
      ? tag.replace('android:launchMode="singleTask"', 'android:launchMode="singleTop"')
      : tag,
  );
  if (patched !== manifest) {
    writeFileSync(manifestPath, patched);
    console.log("[sync-android-resources] MainActivity launchMode 已 patch 为 singleTop（点图标回到离开时的界面）");
  } else if (
    (manifest.match(/<activity\b[^>]*>/g) ?? []).some(
      (tag) => isMainActivityTag(tag) && tag.includes('android:launchMode="singleTop"'),
    )
  ) {
    console.log("[sync-android-resources] MainActivity launchMode 已是 singleTop，无需 patch");
  } else {
    console.warn("[sync-android-resources] 警告：未在 AndroidManifest.xml 中找到 MainActivity 的 launchMode，未做 patch");
  }
} else {
  console.warn("[sync-android-resources] 警告：AndroidManifest.xml 不存在，未做 launchMode patch");
}
