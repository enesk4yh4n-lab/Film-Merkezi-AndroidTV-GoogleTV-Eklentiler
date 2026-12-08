# Tek paket kaynak tanımları

Bu dizin SDK v2 tek P paketlerinin kaynak tanımlarını içerir. Her P kodu katalog ve çözümlemeyi birlikte sunar. Üretim için derlenen imzalı paketler `packages/<P-kodu>/2.0.0/` altındadır ve imzalı indekste listelenir. R paketleri veya paket başına CDN izinleri bulunmaz. Kalıcı site kimlikleri korunur.

Ortak ağ izinlerinin kaynak dosyası `../shared/network-policy.source.json` dosyasıdır. Yeni adres için bu dosya düzenlenir; mevcut imzalı üretim dosyaları elle değiştirilmez. Ağ kuralı değişince politika revizyonu artırılır. Yeni çözümleme davranışı gerekiyorsa runtime kodu da değiştirilir.

Kaynak metadata'sı ile yayımlanmış imzalı manifestler aynı P kodlarını kullanır. Yeni kaynak değişiklikleri üretim indeksine ancak yeni, imzalı paket ve indeks revizyonuyla girer.

Teknik sözleşme ana Android projesindeki `docs/android-plugin-sdk-v2.md` belgesindedir.
