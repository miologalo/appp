# MSS ProxyBot — Update Guide (v2)

## Updated Files (2 ti file-e sob update kora hoyeche)

1. `proxybot/app/src/main/res/layout/activity_main.xml`
   - Accounts row-er pashe `▶ Start` / `⏹ Stop` button (`@+id/btnBotStart`) add kora hoyeche.

2. `proxybot/app/src/main/java/com/sadi/proxybot/MainActivity.kt`
   - **Full Automated Signup State Machine:** `▶ Start` click korle sequential bhabe:
     1. `Create new account` click
     2. `Get Started` click
     3. Random `First name` & `Surname` bosano + `Next` click
     4. Date of birth screen-e `Next` button 2 bar click
     5. Age screen-e random `Age` (20–29) bosano + `Next` click
     6. Popup dialog-e `OK` click
     7. Gender screen-e `Female`/`Male` select + `Next` click
     8. Mobile `number` bosano + `Next` click
     9. `Password` bosano + `Next` click
     10. `Save your login info` page-e `Not now` click
     11. `I agree` button click
     12. `Confirm your mobile number` page-e `Send code via SMS` select + `Continue` click
     13. `OTP` bosano + `Continue` click
   - **Ban / Checkpoint Auto-Recovery:** Account ban, suspend, ba checkpoint-e atke gele nije theke WebView cookie, cache, local storage clear kore (`clearWebViewSessionData()`) porer account diye notun kore shuru korbe.
   - **Active Account Auto-Save:** Account successful hole (`c_user` cookie pawa gele) `uid|password|cookie` format-e save korbe (Accounts -> `⬇ Download` theke `Downloads/MSS/accounts.txt` pawa jabe).
   - **Anti-Ban Protection:** Prottek action-er majhe 1.1s–3.2s random human-like delay ebong realistic pointer/mouse click dispatch add kora hoyeche.
