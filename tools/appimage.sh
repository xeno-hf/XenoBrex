#!/bin/sh
# 把打包好的 Linux 程式資料夾（createDistributable 的 XenoBrex/，或 XenoBrex-*-linux-x64.tar.gz 解開後裡面的 XenoBrex/）
# 包成單一檔案的 AppImage：下載、加執行權限就能跑，不用安裝。
#
#   tools/appimage.sh <程式資料夾> <輸出的 .AppImage> <appimagetool> <runtime>
#
# appimagetool 與 runtime 由呼叫端給（固定版本、核對過 SHA-256 的檔案），這裡不下載任何東西。
# 執行：./XenoBrex-*.AppImage [調校檔]；命令列工具：./XenoBrex-*.AppImage xbrex <參數>
#      （或把 AppImage 用 xbrex 這個名字做個連結再執行）。
# 只在 Linux x86-64 上用（mktemp -d、cp -a、readlink -f 照 GNU coreutils）。
set -eu

[ $# -eq 4 ] || { echo "usage: $0 <app dir> <output .AppImage> <appimagetool> <runtime>" >&2; exit 2; }
app=$1 out=$2 tool=$3 runtime=$4
for f in "$app/bin/XenoBrex" "$app/bin/xbrex"; do
    [ -f "$f" ] && [ -x "$f" ] || { echo "not an app dir (no executable $f)" >&2; exit 1; }
done
[ -f "$app/lib/XenoBrex.png" ] || { echo "missing icon: $app/lib/XenoBrex.png" >&2; exit 1; }
[ -f "$tool" ] && [ -x "$tool" ] || { echo "appimagetool is not an executable file: $tool" >&2; exit 1; }
# 檢查過的那個檔案就是要執行的那個（沒有 / 的名字不會改去 $PATH 裡找）
tool=$(readlink -f -- "$tool")
[ -f "$runtime" ] || { echo "runtime not found: $runtime" >&2; exit 1; }
[ ! -d "$out" ] || { echo "output is a directory: $out" >&2; exit 1; }
outdir=$(dirname -- "$out")
[ -d "$outdir" ] || { echo "output directory does not exist: $outdir" >&2; exit 1; }
# 暫存放在輸出資料夾裡：輸出資料夾不能在程式資料夾裡面（不然會把暫存一起複製進去）
src=$(readlink -f -- "$app"); dst=$(readlink -f -- "$outdir")
case "$dst/" in
    "$src"/*) echo "the output must not be inside the app dir: $out" >&2; exit 1 ;;
esac

# 暫存都放在輸出資料夾裡這一次專用的子資料夾（成功才改名到 $out；不論成敗都整個清掉）
work=$(mktemp -d "$outdir/.appimage-build.XXXXXX")
trap 'rm -rf "$work"' EXIT
dir=$work/XenoBrex.AppDir
mkdir -p "$dir/usr/lib"
# 輸入是連結的話，複製它指向的資料夾
cp -a "$src" "$dir/usr/lib/xenobrex"

cat > "$dir/AppRun" <<'RUN'
#!/bin/sh
# AppImage 的進入點：預設開桌面程式；第一個參數是 xbrex，或用 xbrex 這個名字的連結執行時，改跑命令列工具。
here=$(dirname "$(readlink -f "$0")")
app=$here/usr/lib/xenobrex
if [ "${1-}" = xbrex ]; then
    shift
    exec "$app/bin/xbrex" "$@"
fi
case "$(basename "${ARGV0-}")" in
    xbrex|xbrex.*) exec "$app/bin/xbrex" "$@" ;;
esac
exec "$app/bin/XenoBrex" "$@"
RUN
chmod 755 "$dir/AppRun"

cat > "$dir/xenobrex.desktop" <<'DESK'
[Desktop Entry]
Type=Application
Name=XenoBrex
Comment=aRacer ECU tune file editor
Comment[zh_TW]=aRacer ECU 調校檔編輯器與即時調校
Exec=XenoBrex %f
Icon=xenobrex
Terminal=false
Categories=Utility;
StartupWMClass=xb-app-MainKt
DESK
cp "$app/lib/XenoBrex.png" "$dir/xenobrex.png"
ln -s xenobrex.png "$dir/.DirIcon"

# 輸出到暫存再改名：失敗時不留半個檔
ARCH=x86_64 "$tool" --no-appstream --runtime-file "$runtime" "$dir" "$work/out.AppImage" >&2
chmod 755 "$work/out.AppImage"
mv -f -T "$work/out.AppImage" "$out"
echo "$out"
