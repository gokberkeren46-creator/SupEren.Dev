/**
 * SupEren.Dev — Kendi Sunucum v2 (Google Drive Köprüsü — Klasör TMDB & .geo Desteği)
 *
 * Önerilen Klasör Düzeni (TMDB poster/özet doğrudan KLASÖR ADINDAN okunur, .geo uzantısı direkt oynatılır):
 *   - Film Örneği : Inception (2010)/film.geo   (+ varsa altyazi.srt)
 *   - Dizi Örneği : Breaking Bad/1.bolum.geo, 2.bolum.geo   veya   Breaking Bad/Sezon 1/1.bolum.geo
 *
 * Kurulum (60 saniye, API Key gerekmez, 100 MB+ ve 4K büyük dosyaları kesintisiz oynatır):
 * 1. https://script.google.com adresine gidin ve "Yeni Proje" açın.
 * 2. Bu kodu yapıştırın ve aşağıdaki ROOT_FOLDER_ID kısmına Google Drive klasörünüzün ID'sini yazın
 *    (Drive klasör linkindeki /folders/ sonrasındaki kod).
 * 3. Sağ üstten "Dağıt (Deploy) > Yeni Dağıtım > Tür: Web Uygulaması" seçin:
 *    - Şu kullanıcı olarak çalıştır: Ben (Me)
 *    - Erişimi olanlar: Herkes (Anyone)
 * 4. Verilen `https://script.google.com/macros/s/.../exec` adresini kopyalayıp
 *    CloudStream > Ayarlar > Eklentiler > Kendi Sunucum > Sunucu / Klasör URL kutusuna yapıştırın!
 */
const ROOT_FOLDER_ID = "BURAYA_DRIVE_KLASOR_ID_YAZIN";

function doGet(e) {
  const folderId = (e && e.parameter && e.parameter.folderId) ? e.parameter.folderId : ROOT_FOLDER_ID;
  const token = ScriptApp.getOAuthToken();
  const files = [];
  const root = DriveApp.getFolderById(folderId);
  scanFolder_(root, "", 0, files);

  const output = {
    source: "SupEren-DriveBridge-v2",
    accessToken: token,
    files: files
  };
  return ContentService
    .createTextOutput(JSON.stringify(output))
    .setMimeType(ContentService.MimeType.JSON);
}

function scanFolder_(folder, parentPath, depth, out) {
  if (depth > 4) return;
  const fileIt = folder.getFiles();
  while (fileIt.hasNext()) {
    const f = fileIt.next();
    out.push({
      id: f.getId(),
      name: f.getName(),
      path: parentPath ? (parentPath + "/" + f.getName()) : f.getName(),
      size: f.getSize(),
      mimeType: f.getMimeType()
    });
  }
  const subIt = folder.getFolders();
  while (subIt.hasNext()) {
    const sub = subIt.next();
    const nextPath = parentPath ? (parentPath + "/" + sub.getName()) : sub.getName();
    scanFolder_(sub, nextPath, depth + 1, out);
  }
}
