# Yaren

Yaren, Türkçe konuşarak Android telefonu kullanmayı kolaylaştıran bir asistandır. Kotlin uygulaması komutu cihazda yazıya çevirir. Python ağ geçidi, karar ve araç seçimi için varsayılan olarak **OpenRouter üzerinden Meta Muse Glimmer 30B** (`meta/muse-glimmer-30b`) kullanır. Telefon, seçilen eylemi mevcut izinlerle yürütür ve sonucu denetler.

## Sunucu

`backend/` altında ağ geçidi, Firestore kuralları ve aile rutinleri için bildirim işçisi bulunur.

1. `backend/.env.example` dosyasını `backend/.env` olarak kopyalayın.
2. `OPENROUTER_API_KEY` alanına sunucunun sağlayıcı anahtarını girin. `GATEWAY_TOKEN` için en az 24 karakterlik ayrı ve rastgele bir erişim kodu oluşturun. Telefona yalnızca bu erişim kodu girilir.
3. `backend` dizininde ağ geçidini başlatın.

```sh
uv sync --locked
uv run --locked uvicorn agentic_gateway.main:app --env-file .env --host 127.0.0.1 --port 8000 --no-access-log
```

Telefonun bağlanması için ağ geçidini kendi HTTPS adresiniz üzerinden sunun. `GET /health` hizmetin durumunu verir. Model ve sağlayıcı yönlendirmesi [örnek yapılandırmada](backend/.env.example) bulunur.

## Android

Uygulama Android 14 ve üzerini destekler. Derlemek için JDK 21 ve Android SDK 36 gerekir.

1. Kendi Firebase projenizde `com.agenticdroid` paket adlı Android uygulamasını kaydedin. Authentication bölümünde e-posta/parola ve Google girişini etkinleştirin. Google girişi için kullandığınız imza sertifikasının SHA-1 parmak izini ekleyin.
2. Web OAuth istemcisini içeren güncel `google-services.json` dosyanızı `android/app/` içine yerleştirin.
3. Firestore veritabanını oluşturun. Aile ve rutin verileri için [Firestore kurallarını](backend/firestore.rules) kendi projenize uygulayın.
4. `android/` dizininde Windows için `.\gradlew.bat :app:assembleDebug`, macOS veya Linux için `./gradlew :app:assembleDebug` çalıştırın.

İlk kurulumda uygulamanın bağlantı ayarlarına kendi HTTPS adresinizi ve erişim kodunuzu girin. Ekran kontrolü için Android erişilebilirlik ayarlarından Yaren’i etkinleştirin. Sistem genelinde çağırmak için Yaren’i varsayılan dijital asistan olarak seçebilirsiniz.

## Aile bildirimleri

[Arka plan işçisi](backend/routine_notifications/) zamanı gelen rutinleri kontrol eder ve Firebase Cloud Messaging üzerinden bildirim gönderir. Çalıştırmak için `FIREBASE_PROJECT_ID` değerini ayarlayın ve kendi projenizde Firestore okuma ve FCM gönderme yetkisine sahip bir hizmet kimliğini çalışma ortamına bağlayın. İşçi için tek örnek çalıştırın ve gönderim kaydını saklamak üzere `/var/lib/yaren-notifications` dizinine kalıcı birim bağlayın.

Uygulamayla dağıtılan yazı tipleri ve görsel bileşenlerin lisansları [Android varlıklarında](android/app/src/main/assets/licenses/) bulunur.
