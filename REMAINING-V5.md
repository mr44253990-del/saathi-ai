# Saathi AI v5 — যা হয়নি (সৎ সীমা)

> v5 শেষে যা বাকি আছে — বানিয়ে দাবি করা হয়নি।

## 1. Release APK নেই
- রিপোতে keystore secret (KEYSTORE_BASE64 ইত্যাদি) নেই, তাই workflow-এর release ধাপ skip হয়েছে। keystore secret বসালে পরের বিল্ডে release APK-ও আসবে।

## 2. ফোনে হাতে পরীক্ষা হয়নি
- এই পরিবেশে Android ডিভাইস/এমুলেটর/SDK নেই। CI কম্পাইল + dex-চেকই যাচাই। ফোনে দেখতে হবে: অটো-রিকানেক্ট আসলেই থামে কি না (৫ বার পর), VAD-সহ ভয়েস, বাবল minimize, Accessibility watchdog, Default Assistant থেকে minimized wake, লোকেশন, multi-tap/pinch zoom।

## 3. অটো-রিকানেক্টের root cause কোড-স্তরে প্রমাণিত, লাইভে নয়
- ভুল VAD enum (START_OF_SPEECH_SENSITIVITY_HIGH → START_SENSITIVITY_HIGH) spec-যাচাইয়ে ভুল প্রমাণিত, কিন্তু সার্ভার আসলেই পুরনো মান প্রত্যাখ্যান করত কি না তা ফোনে আসল কী দিয়ে দেখা হয়নি। Backoff/৫-বারে থামা কোড-স্তরে সঠিক।

## 4. ভিডিওর অডিও আসলে শোনা হয়নি
- ফ্রেম-ভিত্তিক বিশ্লেষণ শব্দ শুনতে পারে না; audioTrack() শুধু অডিও ট্র্যাকের অস্তিত্ব জানায়। অডিও ট্রান্সক্রিপশন পাইপলাইন (অডিও বের করে Speech-to-Text-এ পাঠানো) হয়নি।

## 5. ক্যারমে আর পকেট-নিশানা নেই
- strike_carrom এখন সোজা ফ্লিক (GameEngine-এর planCarromFromGrid তুলে দেওয়া হয়েছে)। নিশানা করা শটের জন্য মডেলকে screen_look দেখে gesture_drag দিতে হবে।

## 6. সার্কিট ডিজাইনের বিশেষ ডোমেন-জ্ঞান নেই
- প্লেবুক + Visual লুপ + ResearchEngine ধাপ দেওয়া হয়েছে; কম্পোনেন্টের মান/থিওরির জ্ঞান নেই, প্লেবুকেই লেখা আছে।

## 7. জুম শতাংশ আনুপাতিক, নির্ভুল নয়
- Android কোনো অ্যাপের আসল জুম-স্তর জানায় না; pinch_zoom/zoom_to আঙুলের ফাঁক শতাংশ অনুযায়ী বদলায়।

## 8. ইচ্ছাকৃতভাবে বদলানো হয়নি
- minify/shrink বন্ধ (reflection/Shizuku ভাঙার ঝুঁকি)।
- security-crypto 1.1.0-alpha06 অপরিবর্তিত।
- HomeScreen-এর ছোট হিন্ট লাইনে reconnect কাউন্টার যোগ হয়নি (NowBar-ই কাউন্টারের জায়গা)।
- BubbleService.pendingMinimized companion ফ্ল্যাগ: দুটি minimized wake খুব কাছাকাছি এলে দ্বিতীয়টি প্রথমটির ফ্ল্যাগ খেয়ে ফেলতে পারে (বিরল)।
- reconnect() নতুন সেশন শুরু করে — পুরনো কথোপকথনের context হারায় (v4-র সীমা, অপরিবর্তিত)।
- Blackboard প্লাম্বিং আছে, কিন্তু এজেন্টরা এখনো রিপোর্টে copied:/url: লাইন লেখে না (v4-র সীমা, অপরিবর্তিত)।
