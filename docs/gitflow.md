# Gitflow plugin'i

`dev.restudio.gitflow`, git-flow'un (AVH sürümü) branch akışını (feature, bugfix, release, hotfix, support) ve sürümleri geri alıp ileri almayı IDE'ye getirir. `git flow` komutunu istemez, IDE'nin Git'ini kullanır. AVH'nin `gitflow.*` ayarlarını ve hook'larını okur.

## Kararlar

| Konu | Karar | Neden |
|---|---|---|
| Kendi plugin'imiz | Var olan bir plugin'i fork'lamadık | Asıl ihtiyaç sürümü geri almak. Git-flow plugin'lerinde bu yok |
| Hotfix nereden başlar | Her zaman production branch'inden (`main` ya da `master`) | Yayındaki kodu düzeltir |
| Develop branch'i | Zorunlu değil. Varsa finish sürümü ona da merge eder | Her ekip develop kullanmaz |
| Finish sırası | Merge, tag, tag'i develop'a merge, branch'i sil | AVH ile aynı |
| Feature nereden başlar | Develop varsa oradan, dialog production'ı da seçtirir | AVH ile aynı; bazı ekipler production'dan başlar |
| Test branch'i (test, stage…) | Git ayarı `gitflow.branch.environments`. Ayar yoksa bilinen adlar (test, testing, qa, stage, staging, uat, preprod) aranır | Adlar her ekipte farklı, gerçek bir git-flow ayarı yok |
| Test branch'ine gönder | Branch'i orada merge eder, kullanıcının branch'i ve dosyaları değişmez | Test branch'inden geri merge yapılmaz |
| Hotfix'e al | Feature production'dan başladıysa merge eder. Develop'tan başladıysa yalnız kendi commit'lerini tek commit olarak alır | Develop'taki yayınlanmamış iş hotfix'e girmemeli |
| Test branch'lerini güncelle | Ayrı bir işlem, finish'in parçası değil | Test ortamını ne zaman değiştireceğini ekip seçer |
| Merge request | Branch'i push'lar ve sunucunun sayfasını açar (GitHub, GitLab, Bitbucket, Azure DevOps, Gitea) | Token istemez, kullanıcı metni sayfada görür |
| Push | Ayrı bir seçenek, varsayılan kapalı | Dışarı giden adımı kullanıcı seçer |
| Geri alma (Undo) | Yalnız seçilen değişikliği alır, diğerleri kalır | Ekipte sürüm açmadan merge edenler var, onların işi gitmemeli |
| Sürüme dönme (Go Back) | Ayrı bir işlem. Gidecek değişiklikleri listeler, sürümsüz iş varsa onay ister | Dosyaları birebir o sürüme eşitler |
| İleri alma (Redo) | Geri alınan değişikliği yeni bir hotfix'le geri getirir | Geri alınmış bir branch'i yeniden merge etmek bir şey getirmez |
| Task ile geri alma | Numarayı branch adında ve commit mesajında arar. Jira'ya bağlanmaz | Liste eksik olabilir, dialog bunu söyler |

## Nasıl çalışır

- **Versions** sekmesi Git penceresindedir. Production branch'inin adımlarını gösterir: sürümler ve sürümü olmayan merge'ler.
- Durum çubuğundaki **Git Flow** aynı menüyü açar (Git > Git Flow). Hotfix branch'inde sürümü de gösterir: `Git Flow: v1.0.4`. Menüdeki Go Back, Undo ve Redo sürümü bir listeden seçtirir. Sürümsüz bir değişiklik için Versions sekmesi gerekir.
- Undo, Redo ve Go Back önce çalışma klasörüne dokunmadan hesaplanır (`git merge-tree`). Dialog çakışacak dosyaları başlamadan gösterir.
- Her işlem yeni bir hotfix branch'i açar, geçmişi değiştirmez. Çakışmada IDE'nin merge penceresi açılır. Vazgeçilirse branch'ler eski haline döner.
- Commit mesajındaki trailer'lar hangi değişikliğin geri alındığını söyler. Liste "Undone" durumunu buradan bulur.

## Sınırlar

- Veritabanı migration'ları ve ayarlar geri alınmaz.
- Finish hotfix'i açık bir release branch'ine merge etmez, sadece develop'a eder.
- Support branch'inin finish'i yoktur, AVH'de de yoktur.
- git-flow-next'in ayar biçimi okunmaz.

## Testler

- `./gradlew :gitflow:test`: gerçek geçici repolar. `CombinationTest` rastgele sıralarda sürüm, MR, geri alma, ileri alma ve dönüş yapar; her adımda dosyaları ve listenin durumunu basit bir modelle karşılaştırır. `RESTUDIO_GITFLOW_SEEDS=25` daha çok sıra dener.
- `./gradlew :gitflow:uiTest`: aynı işlemler gerçek IDE'de. `-Prestudio.gitflow.remote=<boş GitHub reposu>` ile push'lar ve MR'lar GitHub'a gider.
