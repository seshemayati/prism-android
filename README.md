# Prism برای اندروید

نسخه اندرویدی [Prism](https://github.com/FortoGraphy/prism-download-manager) — دانلودمنیجر متن‌باز و جایگزین IDM — برای استفاده شخصی، با همان قابلیت‌ها، تنظیمات و پیش‌فرض‌های نسخه دسکتاپ و رابط «Noir» مشکی/لیمویی (طراحی مجدد نسخه 1.1.0 طبق عکس‌های مرجع سپهر). فقط arm64، اندروید ۱۰ به بالا.

## نسخه 1.3.1 — فقط یک اعلان برای کل برنامه
- علت «برای یک دانلود ۲۰ اعلان می‌آید» پیدا شد: پارت‌های متوقف‌شده هر کدام اعلان جدا داشتند؛ شروع یک دانلود یعنی خلاصه + خودش + اعلان همه پارت‌های متوقف. حالا دقیقاً **یک** اعلان دانلود برای کل برنامه هست، همیشه با همان شناسه و به‌روزرسانی درجا: یک دانلود اسم خودش را نشان می‌دهد، چند دانلود تعداد/درصد کلی/سرعت کل با دکمه‌های «توقف همه/ادامه همه/لغو همه». دیگر اعلان فرزند و گروه وجود ندارد؛ اعلان پایان/خطا هم تکی و جایگزین‌شونده است تا ۲۳ پارت ۲۳ اعلان نسازند
- جزیره دیگر با هر به‌روزرسانی بزرگ نمی‌شود: در داده HyperIsland مقدار `enableFloat` اشتباهاً true بود (یعنی «با هر آپدیت بزرگ شو»)؛ حالا false است و `updatable` فعال است، فقط اولین نمایش شناور می‌شود. به‌روزرسانی پیشرفت هم فقط با تغییر درصد صحیح و حداکثر هر ۵ ثانیه پست می‌شود؛ سرعت/زمان باقی‌مانده دیگر اعلان تازه نمی‌سازد. توقف/ادامه/لغو/پایان فوری‌اند

## نسخه 1.3.0 — یک جزیره، اعلان آرام‌تر + سخت‌سازی گزینشی
- HyperIsland: دیگر دو جزیره نمی‌آید که یکی باز نشود. دقیقاً یک اعلان داده جزیره دارد: یک دانلود فعال = همان دانلود؛ چند دانلود = فقط خلاصه (با ضربه و دکمه‌های «توقف همه/لغو همه» که کار می‌کنند) و بقیه اعلان ساده‌اند. اعلان‌های متوقف هم دیگر گروه‌بندی نمی‌شوند تا HyperOS خلاصه خودکار نسازد
- اعلان پشت سر هم نمی‌آید: خلاصه هم مثل بقیه سقف یک به‌روزرسانی در ثانیه دارد (قبلاً از این سقف رد می‌شد)، محتوای یکسان دوباره پست نمی‌شود، و «لغو» اعلان فرزند و خلاصه و سرویس را با هم می‌برد و برنمی‌گردد. در خلاصه دکمه «لغو همه» اضافه شد
- سخت‌سازی گزینشی از نسخه بررسی‌شده (بدون جایگزینی کل پروژه و بدون رگرسیون‌هایش؛ زبان سیستم، اثر انگشت LocalSend، شناسه برنامه و کتابخانه‌های yt-dlp/ffmpeg سر جایشان‌اند): حذف Authorization/Cookie در ریدایرکت بین‌میزبان، گارد zip-slip، سقف عمق Bencode، عدد صحیح دقیق در Json، خطای HTTP 416 دیگر دانلود را الکی کامل نمی‌کند، دیتابیس WAL + ایندکس + نوشتن جزئی/ترنزکشن، چک‌پوینت همگام، خطای دیررس دانلود متوقف را «ناموفق» نمی‌کند (اولویت با ادامه‌ای که هنگام توقف زده شده)، زمان‌بند خارج از ترد اصلی، پاک‌سازی cookies.txt بعد از خطای ویدیو، سقف حجم فایل واردکردنی و گاردهای رابط
- تست: تست‌های JVM (از جمله V130Test تازه)، Robolectric و شبیه‌ساز اندروید ۱۰؛ جزئیات و موارد تست‌نشده روی گوشی واقعی در [docs/QA-1.1.1.md](docs/QA-1.1.1.md)

## نسخه 1.2.1 — رفع اسپم اعلان، کنسل و گیرکردن Pause + تست شبیه‌ساز
- اعلان دیگر پشت سر هم نمی‌آید: امضای اعلان کوانتیزه شد (درصد و بازه سرعت) و سقف سخت یک به‌روزرسانی در ثانیه برای هر اعلان گذاشته شد؛ تغییر وضعیت (توقف/ادامه/پایان) فوری است
- کنسل واقعاً اعلان را می‌برد: قبلاً بعد از کنسل، سرویس یک اعلان جایگزین (placeholder) دوباره پست می‌کرد و اعلان می‌ماند؛ حالا کنسل اعلان فرزند و خلاصه را حذف می‌کند و کال‌بک‌های دیررس پیشرفت نمی‌توانند برش گردانند. کشیدن اعلان متوقف هم همین کار را می‌کند
- گیرکردن روی Pause رفع شد: توقف حالا همان لحظه در دیتابیس ثبت می‌شود و اگر موتور دانلود در جمع‌شدن گیر کند (خواندن بلاک‌شده)، نگهبان بعد از ۴ ثانیه جداش می‌کند تا «ادامه» واقعاً راه بیفتد؛ قبلاً ضربه ادامه در صف انتظار گم می‌شد
- شبیه‌ساز واقعاً همین‌جا بالا آمد و تست شد (اندروید ۱۰، x86_64، بدون شتاب‌دهنده): افزودن دانلود از سرور محلی، پیشرفت و اعلان گروه‌بندی‌شده، توقف/ادامه داخل برنامه، پایان دانلود، جزئیات و تنظیمات. دو باگ اضافه هم از شبیه‌ساز پیدا و رفع شد: دکمه «شروع دانلود» در پنجره افزودن فشرده می‌شد و فهرست هنگام دانلود آن‌قدر بازسازی می‌شد که ضربه‌ها (توقف/بازکردن کارت) گم می‌شدند و اسکرول نمی‌شد
- تست شبیه‌ساز: جریان‌های Maestro در `.maestro/` و ورک‌فلو `.github/workflows/android-test.yml` اضافه شد تا در GitHub Actions (که KVM دارد) اپ روی شبیه‌ساز بالا بیاید و سناریوهای افزودن دانلود/توقف/ادامه/کنسل/همه لینک‌ها/تنظیمات اجرا شوند. توجه: فایل ورک‌فلو را یک بار باید از وب‌سایت GitHub اضافه کنی (دسترسی برنامه Muse به ورک‌فلوها محدود است)؛ بعد از آن هر پوش تست می‌شود

## نسخه 1.2.0 — اعلان دانلود و HyperIsland شیائومی
- اعلان دانلود از نو ساخته شد. علت «کلاً کار نمی‌کند»: کانال اعلان با اهمیت پایین (LOW) ساخته شده بود و اندروید اجازه بالا بردنش را نمی‌دهد؛ روی HyperOS یعنی اعلان مخفی/بی‌صدا. حالا کانال‌های تازه با اهمیت معمولی (بی‌صدا) ساخته می‌شوند و کانال قدیمی حذف می‌شود
- اعلان و برنامه همگام شدند: هر دو از یک منبع زنده (بایت/سرعت موتور) می‌خوانند؛ قبلاً اعلان از دیتابیس می‌خواند و درصد/سرعتش عقب بود. درصد، حجم، سرعت و زمان باقی‌مانده هر ثانیه به‌روز می‌شود؛ دکمه‌ها درست‌اند (هنگام دانلود «توقف»، هنگام توقف «ادامه») و از اعلان هم مثل داخل برنامه کار می‌کنند
- چند دانلود هم‌زمان: یک اعلان خلاصه + اعلان جدا برای هر دانلود (گروه‌بندی‌شده). دانلود متوقف اعلانش با دکمه «ادامه» می‌ماند. پایان دانلود: ضربه روی اعلان فایل را باز می‌کند. خطا: دکمه «تلاش دوباره» و ضربه جزئیات را باز می‌کند
- اگر مجوز اعلان خاموش باشد، بالای صفحه اصلی بنر با دکمه فعال‌سازی می‌آید؛ درخواست مجوز هنگام اولین دانلود انجام می‌شود
- HyperIsland شیائومی: اعلان دانلود روی گوشی‌های شیائومی/ردمی/پوکو داده جزیره (پیشرفت حلقه‌ای، سرعت، دکمه توقف/ادامه) را هم می‌فرستد. نمایش جزیره به اجازه «اعلان فوکوس» شیائومی برای برنامه بستگی دارد؛ در تنظیمات ← پس‌زمینه و مجوزها وضعیت واقعی و دکمه تنظیمات شیائومی و شروع خودکار هست. روی بقیه گوشی‌ها اعلان معمولی کامل کار می‌کند و Android 16 هم Live Update می‌گیرد

## نسخه 1.1.2 — رفع Pause→Resume و آیکون‌های SVG واقعی
- باگ «توقف می‌کنی، ادامه می‌زنی دانلود نمی‌شود» رفع شد: ضربه «ادامه» وقتی اجرای قبلی هنوز در حال جمع‌شدن بود گم می‌شد؛ حالا قصد ادامه یاد می‌ماند و دانلود خودش راه می‌افتد. همچنین ادامه هنگام «در حال اتصال» موتور دوم نمی‌سازد، اعتبارسنج خالی (ETag) دیگر دانلود را از صفر شروع نمی‌کند، توقف هنگام اتصال چک‌پوینت را پاک نمی‌کند و محدودکننده سرعت دیگر قفل نمی‌کند
- همه آیکون‌های متنی/ایموجی با آیکون‌های واقعی SVG از ست متن‌باز Lucide (۹۴ آیکون، مجوز ISC در THIRD_PARTY.md) جایگزین شدند؛ در همه صفحه‌ها، منوها و پنجره‌ها، با رنگ درست در تم تیره/روشن و راست‌چین

## نسخه 1.1.1 — رفع باگ (QA)
- علت «۲۳ پارت متوقف با ۰ بایت»: هر ۲۳ پارت هم‌زمان شروع می‌شدند (بدون سقف) و با کشته‌شدن پروسه همه متوقف برمی‌گشتند؛ حالا پیش‌فرض حداکثر ۳ دانلود هم‌زمان است و پارت‌ها به ترتیب part01 شروع می‌شوند. دانلودهای در صف بعد از مرگ پروسه/به‌روزرسانی دوباره خودکار راه می‌افتند، دکمه «دانلود» همیشه یعنی شروع فوری، و «ادامه» حتی با صف متوقف کار می‌کند. روی کارت آمار هم «N متوقف · شروع همه» آمده
- سرویس پس‌زمینه از همان اول اعلانش را نشان می‌دهد (جلوگیری از کرش Android 12+) و هنگام دانلود قفل بیداری CPU دارد
- اصلاح‌های ظاهری: کارت‌های آمار هم‌ارتفاع با «0 B/s»، نام فایل خوانا (حفظ part و پسوند)، فاصله کارت‌ها و نرفتن زیر ناوبری شناور، آیکن جستجوی واقعی، محو لبه چیپ‌ها، درصد و وضعیت درست وقتی حجم معلوم نیست، «امروز/دیروز» فارسی
- اصلاح‌های کرش/خرابی داده: توقف/حذف هنگام «در حال اتصال» گم نمی‌شود، ادامه روی فایل حذف‌شده فایل خراب نمی‌سازد، مسابقه تقسیم بخش‌ها، هشدار زمان‌بند کهنه، مهاجرت دیتابیس مقاوم، سقف طول نام فایل، اعتبارسنجی ورودی فهرست. جزئیات و روش تست (Robolectric + اسکرین‌شات همه صفحه‌ها) در [docs/QA-1.1.1.md](docs/QA-1.1.1.md)

## نسخه 1.1.0 — طراحی مجدد رابط «Noir»
- رابط کاملاً شبیه عکس‌های مرجع سپهر: پس‌زمینه مشکی خالص، کارت‌های خاکستری تیره با گوشه‌های خیلی گرد و حاشیه مویی، رنگ اصلی لیمویی با متن مشکی، عنوان‌های بزرگ و پررنگ، دکمه‌های دایره‌ای و قرصی، جستجوی قرصی، چیپ‌های فیلتر با شمارش، کارت‌های آمار (سرعت + نمودار کوچک، دانلودهای فعال)، ناوبری شناور قرصی پایین صفحه، تنظیمات گروه‌بندی‌شده با چیپ آیکون، نقشه قطعه‌ها به‌صورت شبکه نقطه‌ای. تم روشن نسخه روشن همین شکل‌هاست و انتخاب رنگ تأکیدی همچنان کار می‌کند (پیش‌فرض لیمویی). قابلیت‌ها، برچسب‌ها و پیش‌فرض‌ها عوض نشده‌اند؛ فقط ظاهر

## نسخه 1.0.1 — اصلاح رابط و «افزودن همهٔ لینک‌ها»
- اصلاح باگ هدر صفحه اصلی (عنوان عمودی و دکمه‌های غول‌پیکر): دکمه‌های آیکونی فشردهٔ ۴۸dp، عنوان تک‌خطی، «افزودن نشانی» به‌صورت دکمه اصلی شناور؛ همین اصلاح در همه صفحه‌ها و پنجره‌ها (هدف لمسی حداقل ۴۸dp، فاصله‌های ۸dp، راست‌چین و حاشیه نوار وضعیت/ناوبری)
- «افزودن همهٔ لینک‌ها» مثل IDM: همهٔ لینک‌های پارت را با هم بچسبانید (متن سایت، HTML، مارک‌داون یا مخلوط)؛ پریزم لینک‌ها را پیدا می‌کند، سری پارت‌ها (part1/part2، ‏.part01.rar، ‏.001/.002، ‏CD1/CD2) را می‌شناسد و مرتب می‌کند، پارت گمشده را هشدار می‌دهد و با یک انتخاب دسته/صف/پوشه/اتصال همه را دانلود می‌کند. از منو، اشتراک‌گذاری، کلیپ‌بورد، چسباندن چند لینک در «افزودن نشانی» و فایل txt/html هم کار می‌کند

## فاز ۵ — نهایی (نسخه 1.0.0) چه دارد؟
- مدل‌های Hugging Face مثل اصل: جستجو و مدل‌های پرطرفدار، چسباندن نام `owner/name` یا پیوند مخزن/مجموعه‌داده (از افزودن، اشتراک یا کلیپ‌بورد)، فهرست فایل با حجم، انتخاب یک کوانتیزاسیون GGUF (پیش‌فرض Q4_K_M) + فایل بینایی mmproj یا وزن‌ها در یک قالب (safetensors) با فایل‌های لازم، حجم کل و فضای خالی، نشان «دانلودشده/در فهرست»
- دانلود مدل با همان موتور چنداتصاله و ادامه‌پذیر، فایل‌های کوچک اول، در `Download/Prism/Models/owner/name` یا پوشه انتخابی (مثلاً پوشه مدل‌های LM Studio با همان چیدمان)، صف «Hugging Face»، بررسی SHA-256 هر فایل با LFS
- مدل محدود/خصوصی با توکن دسترسی: توکن با کلید Android Keystore رمز می‌شود، فقط به سرور Hugging Face فرستاده می‌شود (در ریدایرکت به CDN حذف می‌شود)، همراه دانلود ذخیره نمی‌شود و در خروجی تنظیمات نیست؛ آینه hf-mirror.com یا سرور سفارشی در تنظیمات
- Prism Send سازگار با LocalSend: دستگاه‌های نزدیک روی همان وای‌فای (Prism و LocalSend) خودکار پیدا می‌شوند؛ ارسال فایل، پوشه با حفظ ساختار و متن به یک یا چند دستگاه؛ درخواست ورودی با انتخاب فایل، PIN، «همیشه از این دستگاه بپذیر» برای دستگاه تأییدشده، پیشرفت و لغو، متن دریافتی با کپی/اشتراک، تاریخچه
- امنیت Send: HTTPS با گواهی خودامضا در Android Keystore و فینگرپرینت؛ هویت دستگاه تأییدشده پین می‌شود و اگر عوض شود چیزی فرستاده نمی‌شود. گزینه HTTP ساده هم هست (مثل خاموش‌کردن رمزنگاری LocalSend). دریافت در `Download/Prism/Prism Send` یا پوشه انتخابی و نمایش در فهرست دانلود
- سخت‌سازی: فهرست بزرگ روان (بازیافت نما و آماده‌سازی یک‌گذر)، حالت خالی همه فهرست‌ها، توضیح دسترسی دکمه‌ها، راهنمای مجوز اعلان/باتری/هشدار دقیق در تنظیمات
- صادقانه: کشف چندپخشی، شبکه Hugging Face و سازگاری واقعی با LocalSend روی گوشی و شبکه محلی هنوز تست نشده‌اند؛ تست‌های خودکار درون‌پردازه‌ای‌اند

| فاز | نسخه | وضعیت |
|---|---|---|
| ۱ هسته | 0.1.0 | تمام |
| ۲ دسته‌ای/دریافت‌کننده/پروکسی/زمان‌بند | 0.2.0 | تمام |
| ۳ HLS/DASH/FTP/تورنت | 0.3.0 | تمام |
| ۴ ویدیو/MP3 و ابزارها | 0.4.0 | تمام |
| ۵ مدل HF، Prism Send، سخت‌سازی | 1.0.0 | تمام |
| اصلاح رابط + افزودن همهٔ لینک‌ها | 1.0.1 | تمام |
| طراحی مجدد رابط Noir | 1.1.0 | تمام |
| رفع باگ QA | 1.1.1 | تمام |
| رفع Pause→Resume + آیکون SVG | 1.1.2 | تمام |
| اعلان دانلود + HyperIsland | 1.2.0 | تمام |
| رفع اسپم/کنسل اعلان + گیر Pause + تست شبیه‌ساز | 1.2.1 | تمام |
| یک جزیره HyperIsland + اعلان آرام‌تر + سخت‌سازی گزینشی | 1.3.0 | تمام |

## فاز ۴ (نسخه 0.4.0) چه دارد؟
- ویدیو و MP3 مثل اصل: چسباندن/اشتراک‌گذاری لینک صفحه، بررسی با yt-dlp داخلی (همان ۱۸۰۰+ سایت اصل)، انتخاب کیفیت MP4 تا بهترین موجود و MP3/M4A/Opus/FLAC، زیرنویس (تعبیه و/یا فایل کنار ویدیو، زبان و خودکار)، فصل‌بندی، تصویر بندانگشتی و فراداده، SponsorBlock (خاموش/علامت‌گذاری فصل/حذف)، فهرست پخش با انتخاب ویدیوها، «فقط یک بخش»، شتاب‌دهی با موتور چنداتصاله برای فرمت‌های مستقیم و برگشت به yt-dlp هنگام خطا؛ کوکی/هدر/پروکسی فاز ۲ اعمال می‌شود
- yt-dlp و ffmpeg داخل APK هستند (arm64، حدود ۵۴ مگابایت) چون اندروید اجرای فایل دانلودشده در داده برنامه را ممنوع می‌کند (W^X)؛ جزئیات و مجوزها در [THIRD_PARTY.md](THIRD_PARTY.md). اولین استفاده یک بار آن‌ها را باز می‌کند. اجرای روی گوشی هنوز تست نشده است
- ترکیب صدای جدا HLS/DASH در یک MP4/MKV با ffmpeg؛ اگر نشد، دو فایل جدا با نام روشن می‌مانند. تبدیل TS/MKV به MP4 (تنظیم اصل) هم هست
- ابزارها مثل اصل: تبدیل فرمت (ویدیو/صدا/تصویر)، کاهش حجم با حجم هدف (دوپاس)، استخراج MP3، برش، ساخت ZIP از فایل/پوشه، استخراج zip و tar و tar.gz؛ rar و 7z در اندروید هنوز نیست و صریح گفته می‌شود. کارها یکی‌یکی در همان فهرست/صف/اعلان اجرا می‌شوند

## فاز ۳ (نسخه 0.3.0) چه دارد؟
- HLS: پلی‌لیست اصلی و رسانه، انتخاب کیفیت (پهنای‌باند/وضوح/کدک) و فقط‌صدا، دانلود موازی بخش‌ها، رمزگشایی AES-128، بخش آغازین fMP4 ‏(EXT-X-MAP)، بخش‌های بازه‌بایتی، ضبط استریم زنده تا توقف کاربر، ادامه از وضعیت ذخیره‌شده؛ خروجی ‎.ts یا ‎.mp4 و صدای جدا در فایل ‎.audio (ترکیب در MP4 در فاز ۴ با ffmpeg)
- DASH: تجزیه MPD ایستا و زنده (پایه)، انتخاب ویدیو و صدا، SegmentTemplate با ‎$Number$/$Time$ و خط زمانی، SegmentList و SegmentBase، دانلود موازی و ادامه؛ ویدیو و صدا دو فایل جدا
- FTP/FTPS: حالت passive، چنداتصاله با REST، ‏FTPS صریح (AUTH TLS) و ضمنی (پورت 990)، ورود ناشناس/کاربری، ادامه با بررسی SIZE/MDTM؛ پروکسی فقط SOCKS5
- BitTorrent و magnet: فایل ‎.torrent و لینک magnet (دریافت متادیتا از همتایان)، انتخاب فایل و اولویت، ردیاب HTTP/UDP، ‏DHT، تبادل همتا (PEX)، انتخاب قطعه rarest-first و endgame، بررسی SHA-1، ادامه از بیت‌فیلد ذخیره‌شده، اشتراک‌گذاری (seeding) با سقف نسبت/زمان، درگاه ورودی با نگاشت UPnP/NAT-PMP؛ جزئیات با نقشه قطعه‌ها، همتایان، ردیاب‌ها و فایل‌ها
- هر چهار نوع در همان فهرست، صف‌ها، دسته‌ها، زمان‌بند، اعلان و سرویس پس‌زمینه دانلودهای HTTP هستند؛ مهاجرت دیتابیس v2→v3 فقط افزودنی است

## فاز ۲ (نسخه 0.2.0) چه دارد؟
- دانلود دسته‌ای: الگوی نشانی مثل `[001-120]` و `[a-z]` (با گام و جهت نزولی)، جای‌گذاری فهرست، واردکردن از فایل متنی و کلیپ‌بورد، انتخاب با چک‌باکس
- دریافت‌کننده سایت (Site Grabber): خزش با عمق و محدوده (همان میزبان/همان سایت/این پوشه/هر سایت)، فیلتر پسوند و حجم، ورود با نام کاربری/کوکی، پروژه‌های ذخیره‌شده
- پروکسی کلی و هر دانلود (بدون/سیستم/HTTP/HTTPS/SOCKS5 با دورزدن و فهرست مجاز)، احراز هویت Basic/Digest/NTLM، هدر و کوکی سفارشی، Referer و User-Agent
- میرور (چند نشانی برای یک فایل با بررسی حجم و چرخش بین آن‌ها) و «تازه‌سازی نشانی دانلود» بدون از دست رفتن پیشرفت
- چک‌سام MD5/SHA-1/SHA-256 با بررسی خودکار هنگام پایان و بررسی دستی
- زمان‌بند صف‌ها: ساعت شروع/توقف، روزهای هفته، یک‌باره، تلاش مجدد ناموفق‌ها، اعلان یا توقف صف هنگام پایان؛ بعد از راه‌اندازی مجدد گوشی هم برقرار می‌ماند
- پشتیبان‌گیری: خروجی/ورودی JSON تنظیمات و فهرست دانلودها؛ سطل زباله و پاک‌کردن تاریخچه کامل
- گذرواژه‌ها با کلید Android Keystore رمز می‌شوند و در خروجی تنظیمات نمی‌آیند

## فاز ۱ (نسخه 0.1.0) چه دارد؟
- دانلود چنداتصاله تا ۳۲ اتصال با تقسیم پویای بخش‌ها؛ ادامه بعد از توقف، بستن برنامه و مرگ پروسه
- صف‌ها، دسته‌بندی‌ها (همان ۷ دسته اصل + سفارشی)، محدودیت سرعت کلی/صف/هر دانلود
- ذخیره در `Download/Prism` با زیرپوشه دسته‌بندی، یا پوشه دلخواه و کارت حافظه
- سرویس پس‌زمینه با اعلان پیشرفت و دکمه توقف/ادامه؛ پنجره پایان دانلود
- تم روشن/تیره/سیستم، ۶ رنگ اصلی اصل، هر ۲۰ زبان اصل (پیش‌فرض زبان سیستم، فارسی راست‌چین با تاریخ جلالی)
- Share و Open with برای لینک‌ها، تشخیص لینک کلیپ‌بورد، جستجو و مرتب‌سازی، سطل زباله
- جزئیات دانلود با نقشه بخش‌ها و نمودار سرعت مثل اصل

همه فازها تمام شده‌اند؛ جزئیات در [docs/PHASES.md](docs/PHASES.md) و چک‌لیست تطابق با اصل در [docs/FIDELITY.md](docs/FIDELITY.md) است.

## نصب
فایل APK را از بخش Releases همین ریپو بگیرید و نصب کنید. چون برنامه امضای فروشگاهی ندارد، اندروید ممکن است هشدار نصب از منبع ناشناس بدهد؛ اجازه بدهید.

## ساخت از سورس
نیازمند JDK 17 و Android SDK (build-tools 34 و platform android-34). بدون Gradle:

```bash
bash tests/run-tests.sh   # تست موتور دانلود
bash build.sh             # خروجی: build/prism-android-v1.3.1.apk (yt-dlp/ffmpeg از Maven Central با بررسی SHA-256 گرفته می‌شوند)
```

در گیت‌هاب هم با هر push، ورک‌فلو `.github/workflows/build.yml` تست و بیلد را اجرا و APK را به‌عنوان artifact می‌گذارد؛ با تگ نسخه (`v*`) APK به Release وصل می‌شود.

## ذخیره‌سازی و مجوزها
- پیش‌فرض: `Download/Prism/<دسته‌بندی>` از راه MediaStore؛ فایل تا پایان دانلود pending می‌ماند.
- پوشه دلخواه/کارت حافظه: با انتخابگر سیستم (SAF) و مجوز ماندگار؛ فایل ناتمام پسوند `.prismpart` دارد و در پایان تغییر نام می‌دهد.
- مدل‌ها: `Download/Prism/Models/[datasets/]owner/name` یا پوشه انتخابی؛ دریافتی‌های Prism Send: `Download/Prism/Prism Send` یا پوشه انتخابی.
- مجوزها: اینترنت، وضعیت شبکه و وای‌فای و چندپخشی (کشف Prism Send)، سرویس پس‌زمینه (ادامه دانلود/انتقال با برنامه بسته)، اعلان، هشدار دقیق برای زمان‌بند. مجوز دسترسی کلی به حافظه خواسته نمی‌شود. راهنمای باتری/اعلان/هشدار دقیق در تنظیمات «پس‌زمینه و مجوزها» است.

## مجوز و نسبت
بر اساس Prism دسکتاپ (FortoGraphy/prism-download-manager) با مجوز MIT؛ فایل‌های زبان، آیکون و مقادیر طراحی اصل با همان مجوز کپی شده‌اند. متن کامل در [LICENSE](LICENSE).

---

# Prism for Android

Android port of [Prism](https://github.com/FortoGraphy/prism-download-manager), the open-source IDM alternative — personal use, same features, settings and defaults as upstream, with a black/lime "Noir" interface (v1.1.0 redesign per Sepehr's reference photos). arm64 only, Android 10+.

## v1.3.1 — Exactly one notification for the whole app
- Root cause of "one download spawns 20 notifications": every paused part file had its own notification, so starting one download posted summary + itself + one per paused part. Now there is exactly **one** download notification, always the same id, updated in place: a single download shows its name; several show aggregate count/overall percent/total speed with Pause all / Resume all / Cancel all. No child notifications, no group; completion/error are single in-place one-offs so 23 parts cannot stack 23 alerts
- The island no longer expands on every update: the HyperIsland payload wrongly set `enableFloat: true` ("expand on update"); it is now false with `updatable: true`, floating only on first appearance. Progress posts only on integer-percent change, at most every 5s; speed/ETA never force a post. Pause/resume/cancel/complete stay immediate

## v1.3.0 — One island, calmer notifications + selective hardening
- HyperIsland: no more two islands with one unopenable. Exactly one notification carries the focus payload: a single active download carries it itself; with several, only the summary does (working tap + Pause all/Cancel all) and children stay plain. Paused-only notifications are no longer grouped, so HyperOS cannot synthesize an auto-summary
- No back-to-back notifications: the summary now obeys the same 1-update/sec cap as children (it used to bypass it), identical content is never re-posted, and Cancel removes child + summary + foreground service with no resurrection. Summary gained a Cancel all action
- Selective hardening cherry-picked from the reviewed upload (not a wholesale replacement; its regressions stayed out — System language, LocalSend fingerprint pinning, applicationId and the native yt-dlp/ffmpeg libs are unchanged): cross-host redirect credential stripping, zip-slip guard, Bencode depth cap, exact large integers in Json, HTTP 416 no longer fake-completes, DB WAL/indexes/partial writes/transactions, synchronous checkpoint merge, a late error cannot fail a paused download (a Resume tapped while pausing wins), scheduler off the main thread, cookies.txt cleanup after video errors, import size caps, UI lifecycle guards
- Tests: JVM suite (incl. new V130Test), Robolectric, and the API 29 emulator; details and on-device unverified items in [docs/QA-1.1.1.md](docs/QA-1.1.1.md)

## v1.2.1 — Notification spam/cancel + stuck Pause fixes, emulator tests
- Notifications no longer arrive back-to-back: signatures are quantized (percent + speed buckets) with a hard cap of one update per second per notification; state changes still post immediately
- Cancel really dismisses: the service used to re-post a placeholder after cancel, leaving the notification in the shade; cancel now removes child + summary and late progress callbacks cannot resurrect it
- Stuck Pause fixed: pause is recorded immediately and a watchdog detaches a runner stuck winding down after 4s so Resume actually restarts; previously the Resume tap was lost
- Emulator actually booted and driven here (API 29 x86_64, software mode): add download from a local server, progress + grouped notification, in-app Pause/Resume, completion, details, Settings. Two extra bugs found in the emulator and fixed: squeezed "Start download" button in the Add dialog, and list rebinding on every progress tick eating taps/scroll
- Emulator testing: Maestro flows in `.maestro/` plus `.github/workflows/android-test.yml` (GitHub Actions has KVM). Add the workflow file once via the GitHub web UI (the Muse GitHub App cannot push workflow files), then every push is emulator-tested

## v1.2.0 — Download notifications + Xiaomi HyperIsland
- Notification system rebuilt. Root cause of "doesn't work at all": the channel was created at IMPORTANCE_LOW and Android never lets an app raise it afterwards — on HyperOS that means a silent/minimized notification. Fresh silent DEFAULT-importance channels replace it; the legacy channel is deleted.
- Notification and app now share one live source of truth (engine bytes/speed); the notification previously read the DB and lagged behind. Percent, size, speed and ETA refresh every second; actions are state-correct (Pause while running, Resume while paused) and work from the shade exactly like in-app.
- Several downloads: one summary + grouped per-download notifications. Paused downloads keep a resumable notification. Completion tap opens the file; error has Retry and tap opens details.
- If notification permission is off, a banner on the main screen offers a one-tap fix; permission is requested at the first download.
- Xiaomi HyperIsland: on Xiaomi/Redmi/POCO the download notification also carries the focus-island payload (circular progress, speed, pause/resume). Rendering depends on Xiaomi's per-app focus-notification permission; Settings > Background & permissions shows the real status with deep links to Xiaomi settings and autostart. Elsewhere the rich standard notification is used; Android 16 gets Live Updates attributes.

## v1.1.2 — Pause→Resume fix and real SVG icons
- Fixed "pause, then resume won't download": a Resume tap while the old run was still winding down was silently dropped; resume intent is now remembered and the download restarts itself. Resume during connecting no longer spawns a second engine, empty ETag validators no longer restart from zero, pause during connecting no longer wipes the checkpoint, and the rate limiter can no longer deadlock.
- All glyph/emoji icons replaced with real SVG icons from the open-source Lucide set (94 icons, ISC license in THIRD_PARTY.md) across every screen, menu and dialog, tinted for dark/light themes and RTL-mirrored where directional.

## v1.1.0 — "Noir" UI redesign
- Interface restyled after Sepehr's reference photos: pure-black canvas, very dark gray cards with huge corner radius and hairline borders, lime primary with black text, big bold titles, circular icon buttons and pill controls, pill search, filter chips with counts, stat cards (speed + sparkline, active downloads), floating pill bottom navigation, grouped settings cards with icon chips, dot-grid segment map. Light theme is the same shapes on white; accent picker still works (lime by default). Features, labels and defaults unchanged — visual only

## v1.0.1 — UI fix + "Add all links"
- Fixed the broken main-screen header (vertical title, giant buttons): compact 48dp icon buttons, single-line title, Add URL as the primary floating action; the same fix across every screen/dialog (≥48dp touch targets, 8dp spacing rhythm, RTL mirroring, status/nav-bar insets)
- IDM-style "Add all links": paste all part links together (site text, HTML, markdown, mixed); Prism extracts every link, recognizes part series (part1/part2, .part01.rar, .001/.002, CD1/CD2), sorts them in part order, warns about missing parts, and downloads the chosen set with one category/queue/folder/connections choice. Works from the menu, Share, clipboard, pasting several links into Add URL, and .txt/.html import

## Phase 5 — final (v1.0.0)
- Hugging Face models like upstream: search + trending, paste an `owner/name` or a repo/dataset link (Add, Share or clipboard), file list with sizes, one GGUF quantization picker (Q4_K_M by default) + mmproj vision file, or weights in one format (safetensors) with the essentials, total size + free space, Downloaded/In-the-list badges
- Model files download through the same multi-connection, resumable engine, small files first, into `Download/Prism/Models/owner/name` or a picked folder (e.g. LM Studio's models folder, same owner/name layout), in the "Hugging Face" queue, each file SHA-256-verified against its LFS oid
- Gated/private models with an access token: stored encrypted with an Android Keystore key, sent only to the Hugging Face server (stripped on redirect to the CDN), never stored with a download or in settings export; hf-mirror.com preset or a custom server in Settings
- Prism Send, LocalSend-compatible: nearby devices on the same Wi-Fi (Prism and LocalSend) are discovered automatically; send files, folders (structure preserved) and text to one or several devices; incoming-request prompt with per-file choice, PIN, "always accept" for verified favourites, progress + cancel, received text with copy/share, history
- Send security: HTTPS with a self-signed certificate in the Android Keystore and fingerprint pinning — if a verified device's identity changes, nothing is sent. Plain HTTP is an option (like LocalSend with encryption off). Received files land in `Download/Prism/Prism Send` or a picked folder and show in the download list
- Hardening: smooth large lists (view recycling, one-pass list prep, throttled progress), empty states everywhere, accessibility descriptions, notification/battery/exact-alarm guidance in Settings
- Honestly: multicast discovery, the Hugging Face network and real LocalSend interop are not yet tested on a phone + LAN; automated tests are in-process

| Phase | Version | Status |
|---|---|---|
| 1 Core | 0.1.0 | Done |
| 2 Batch/grabber/proxy/scheduler | 0.2.0 | Done |
| 3 HLS/DASH/FTP/torrent | 0.3.0 | Done |
| 4 Video/MP3 + tools | 0.4.0 | Done |
| 5 HF models, Prism Send, hardening | 1.0.0 | Done |
| UI fix + Add all links | 1.0.1 | Done |
| Noir UI redesign | 1.1.0 | Done |

## Phase 4 (v0.4.0)
- Video & MP3 like upstream: paste/share a page URL, probe with bundled yt-dlp (the same 1800+ sites), MP4 quality picker up to best available plus MP3/M4A/Opus/FLAC, subtitles (embed and/or sidecar files, languages, auto-generated), chapters, thumbnail and metadata embedding, SponsorBlock (off/mark chapters/remove), playlist entry selection, "Only a part", accelerated multi-connection download of direct formats with yt-dlp fallback; Phase 2 cookies/headers/proxy apply
- yt-dlp and ffmpeg ship inside the APK (arm64, ~54 MB) because Android forbids executing files downloaded into app data (W^X); see [THIRD_PARTY.md](THIRD_PARTY.md) for sources, hashes and licenses. First use unpacks them once. On-device exec is not yet tested
- Separate HLS/DASH audio is muxed into one MP4/MKV with ffmpeg; on failure the two clearly-named files stay. Optional TS/MKV-to-MP4 remux (upstream setting) included
- Tools like upstream: convert format (video/audio/image), make smaller to a target size (two-pass), extract MP3, trim, pack files/folders into ZIP, extract zip/tar/tar.gz; rar/7z are not supported on Android yet and say so plainly. Jobs run one at a time in the same list/queues/notifications

## Phase 3 (v0.3.0)
- HLS: master + media playlists, quality picker (bandwidth/resolution/codecs) and audio-only, parallel segment download, AES-128 decryption, fMP4 init segments (EXT-X-MAP), byte-range segments, live recording until you stop it, resume from persisted segment state; output .ts or .mp4 with separate audio in an .audio file (muxing into one MP4 comes with ffmpeg in Phase 4)
- DASH: static and dynamic (live basics) MPD parsing, video+audio selection, SegmentTemplate ($Number$/$Time$, duration and timeline), SegmentList, SegmentBase, parallel fetch and resume; video and audio are separate files
- FTP/FTPS: passive mode, multi-connection via REST, explicit FTPS (AUTH TLS) and implicit FTPS (port 990), anonymous/user login, resume validated by SIZE/MDTM; SOCKS5 proxy only
- BitTorrent + magnet: .torrent files and magnet links (metadata fetched from peers), file selection and priorities, HTTP/UDP trackers, DHT, peer exchange, rarest-first + endgame picking, SHA-1 verification, resume from persisted bitfield, seeding with ratio/time limits, incoming port with UPnP/NAT-PMP mapping; details with pieces map, peers, trackers and files
- All four kinds share the download list, queues, categories, scheduler, notifications and foreground service with HTTP downloads; the v2→v3 database migration is additive only

## Phase 2 (v0.2.0)
- Batch downloads: address patterns like `[001-120]` and `[a-z]` (step + descending), paste a list, import a text file or the clipboard, checkbox selection
- Site Grabber: crawl with depth and scope (same host/site/folder/any), extension and size filters, login via username/cookies, saved projects
- Global and per-download proxy (none/system/HTTP/HTTPS/SOCKS5 with bypass and only-for lists), Basic/Digest/NTLM auth, custom headers and cookies, Referer and User-Agent
- Mirrors (several addresses for one file, size-validated, workers rotate) and "Refresh download address" without losing progress
- MD5/SHA-1/SHA-256 checksums, verified on completion and on demand
- Queue scheduler: start/stop times, weekdays, once, retry failed, notify or stop queue when finished; survives reboot
- Backup: JSON export/import of settings and the download list; full trash and history clearing
- Passwords are encrypted with an Android Keystore key and excluded from settings export

## Phase 1 (v0.1.0)
- Multi-connection downloads up to 32 connections with dynamic segment splitting; resume after pause, app close and process death
- Queues, categories (the 7 upstream built-ins + custom), global/queue/per-download speed limits
- Saves to `Download/Prism` with category subfolders, or a custom folder / SD card via SAF
- Foreground service with progress notification and pause/resume actions; completion dialog
- Light/dark/system themes, the 6 upstream accents, all 20 upstream languages (system default, RTL for fa/ar, Jalali dates for Persian)
- Share / Open with for links, clipboard link detection, search and sorting, trash
- Download details with segment map and speed graph, like upstream

All phases are done; details in [docs/PHASES.md](docs/PHASES.md), fidelity checklist in [docs/FIDELITY.md](docs/FIDELITY.md).

## Install
Get the APK from this repo's Releases and install it. It is debug-signed, so Android may warn about unknown sources — allow it.

## Build from source
Needs JDK 17 and the Android SDK (build-tools 34, platform android-34). No Gradle:

```bash
bash tests/run-tests.sh
bash build.sh   # -> build/prism-android-v1.3.1.apk (fetches yt-dlp/ffmpeg from Maven Central, SHA-256 verified)
```

GitHub Actions (`.github/workflows/build.yml`) runs tests + build on every push, uploads the APK as an artifact, and attaches it to a Release on version tags (`v*`).

## Storage & permissions
Default `Download/Prism/<category>` via MediaStore (pending until complete); models in `Download/Prism/Models/[datasets/]owner/name`, Prism Send receipts in `Download/Prism/Prism Send`; custom folder/SD card via the system picker (SAF, persisted permission, `.prismpart` until renamed). Permissions: internet, network/Wi-Fi state + Wi-Fi multicast (Prism Send discovery), foreground service, notifications, exact alarms for the scheduler. No broad storage permission. Battery/notification/exact-alarm guidance lives in Settings → Background & permissions.

## License & attribution
Based on desktop Prism (FortoGraphy/prism-download-manager), MIT licensed; upstream locale files, icon and design-token values are copied under that license. See [LICENSE](LICENSE).
