# Saathi AI v4 — যা হয়নি (সৎ সীমা)

> v4 (কমিট 12871b5, CI 46141129298 সবুজ, debug APK b37) শেষে যা বাকি আছে — বানিয়ে দাবি করা হয়নি।

## 1. Release APK নেই
- রিপোতে keystore secret (KEYSTORE_BASE64 ইত্যাদি) নেই, তাই workflow-এর release ধাপ skip হয়েছে। keystore secret বসালে পরের বিল্ডে release APK-ও আসবে — workflow ইতিমধ্যে debug+release দুটোই কপি করে।
- GitHub Release v1.0.0-build37-তে শুধু debug APK আছে।

## 2. ফোনে হাতে পরীক্ষা হয়নি
- এই পরিবেশে Android ডিভাইস/এমুলেটর/SDK নেই। CI কম্পাইল + dex-চেক + APK যাচাই হয়েছে, কিন্তু নিচেরগুলো ফোনে ইনস্টল করে হাতে যাচাই দরকার: BackHandler/backstack, bubble minimize, ভয়েস স্থিরতা (VAD field নাম রানটাইমে যাচাই হয়নি), লোকেশন/GPS, screen_tap verify, ApprovalGate প্রম্পট।

## 3. Blackboard ভরে না (এখনো)
- প্লাম্বিং তৈরি (map + পার্সার + ধাপে পাস), কিন্তু কোনো এজেন্ট এখনো রিপোর্টে `copied:`/`url:`/`tab:`/`form:` লাইন লেখে না। BrowserAgent-এর মাল্টি-সাইট রেসিপি (A খুলে কপি → B → A-তে ফিরে paste) এই রাউন্ডে করা হয়নি।

## 4. সার্কিট ডিজাইনের বিশেষ কিছু নেই
- কোডবেসে "circuit/সার্কিট" শব্দই নেই; সার্কিট অ্যাপে কাজ করতে হলে generic Visual লুপ (screenshot → tap → verify) ভরসা। কম্পোনেন্ট প্যালেট/ওয়্যারিং-এর ডোমেন-জ্ঞান নেই।

## 5. reconnect() নতুন সেশন শুরু করে
- voice/model বদলে "এখনই প্রয়োগ" চাপলে পুরনো কথোপকথনের context হারায় (ইচ্ছাকৃত — resume করলে নতুন voice/model প্রযোজ্য হতো না)।

## 6. লোকেশন টুল ApprovalGate-এ LOW
- `get_current_location`/`save_location`/`navigate_to` নামে বা args-এ "location share" শব্দবন্ধ নেই, তাই classify LOW হয় — অনুমোদন-প্রম্পট ছাড়াই চলে। Gate-এর শব্দতালিকা বদলানো হয়নি।

## 7. HIGH-এ ডাবল-প্রম্পট সম্ভব
- `agent_run`/`engine_start` পথে execute-স্তরে একবার + Orchestrator-এ আরেকবার অনুমোদন চাইতে পারে।

## 8. SideRail স্ক্রল আনুমানিক
- সেকশন উচ্চতা নির্দিষ্ট নয় বলে নিখুঁত pixel offset নয়, ভগ্নাংশ-ভিত্তিক স্ক্রল।

## 9. ইচ্ছাকৃতভাবে বদলানো হয়নি
- minify/shrink বন্ধ (reflection/Shizuku ভাঙার ঝুঁকি)।
- `security-crypto 1.1.0-alpha06` অপরিবর্তিত (alpha লাইব্রেরি দিয়ে API key এনক্রিপ্ট করা — স্থিতিশীল সংস্করণে যাওয়া উচিত, এই রাউন্ডে নয়)।
- Mic level throttle করা হয়নি।
- `ApprovalGate.classify()` substring-ভিত্তিক (যেমন `system_setting_put` সাধারণত LOW) — আগের দুর্বলতা।

## 10. CI সতর্কতা
- Node.js 20 / setup-java v4 deprecation সতর্কতা আছে (বিল্ড ভাঙে না; একসময় v5-এ যেতে হবে)।
