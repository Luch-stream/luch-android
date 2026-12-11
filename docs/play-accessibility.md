# Google Play and "Luch: control from a TV" (the accessibility service)

The phone obeys a TV's input while it shows its screen there (PROTOCOL.md 4i, "On the sender") through an
accessibility service of its own, `ControlService`, "Luch: control from a TV". Google Play lets an app use the
`AccessibilityService` API outside of tools for people with disabilities only with a declaration in the Play Console
and a prominent disclosure in the app. This page holds what that needs, as the service really is, and the text to
paste. Nothing here has been submitted; check the policy pages again before submitting (Play Console Help: "Use of
the AccessibilityService API", and the User Data policy's "Prominent disclosure and consent requirement").

The other accessibility service, `SleepService` ("Luch: turning off from a computer", on a TV only), has its own
needs and is not covered here.

## What the service does (keep this true)

- It does nothing until the phone shows its screen on a TV, that TV asks for control, and the person allows it
  ("May <TV> control this phone?": once, always for that TV, or no). Control ends with the show.
- It makes gestures (`dispatchGesture`: taps, drags, swipes for scrolling), presses Back and Home
  (`performGlobalAction`), and draws a small pointer in an accessibility overlay that cannot be touched.
- It types the TV keyboard's keys into the text field that has the input focus: it reads that field's text, its
  selection, whether it is one line and whether it is a password field (`findFocus(FOCUS_INPUT)`), and sets its text
  and selection (`ACTION_SET_TEXT`, `ACTION_SET_SELECTION`, and copy, cut, paste, focus, the IME's Enter action).
- For Tab it finds the next field (`focusSearch`) and focuses it. It receives no accessibility events
  (`onAccessibilityEvent` is empty) and reads no other part of any window.
- Nothing it reads is stored, logged or sent. It stays in the phone's memory while control lasts (the text and
  selection Luch set, a moment ago, for the next key; in a password field what Luch typed there) and is dropped when
  control ends. The log names no keys or text. (The screen itself goes
  to the TV through `MediaProjection`, which the person starts separately; that is not the accessibility service.)
- It is not a tool for people with disabilities: `android:isAccessibilityTool` stays unset (false).

If any of this changes (another part of the screen read, anything kept or sent), the declaration, the disclosure
(`control_disclosure_text`), the service's description (`control_service_description`) and this page change with it.

## The in-app disclosure

`ControlDisclosure` shows it before the accessibility settings open: the "cannot control this phone" notification
(the TV asked and the service is off) opens it, and only "Agree and turn on" goes on to the settings; "No thanks",
Back or closing it opens nothing. It is in every build (github, fdroid, play). Play's requirements it meets: shown in
the app's normal use, not only in the description or privacy policy; says what is accessed and how it is used; asks
for an affirmative action; nothing is turned on by the app itself (the person turns the switch in Settings).

English (strings.xml `control_disclosure_*`):

> **Control from a TV**
>
> Luch uses Android's accessibility service API (AccessibilityService) for "Luch: control from a TV".
>
> When this phone shows its screen on a TV and you allow that TV to control it, the service carries out the TV's
> touches, swipes and scrolling, Back and Home, and types the TV keyboard's keys into the text field you are editing.
>
> To type, it reads the text field that has the input focus (its text and cursor; for Tab, which field is next), and
> only while a TV you allowed controls this phone. It does not read the rest of the screen, collects nothing, keeps
> nothing once control ends, and sends nothing anywhere: nothing it reads leaves the phone.
>
> It does nothing until you allow a TV (once, or always for that TV). You can turn it off at any time in Settings ›
> Accessibility.
>
> [No thanks] [Agree and turn on]

Russian (values-ru):

> **Управление с ТВ**
>
> Luch использует API специальных возможностей Android (AccessibilityService) для «Luch: управление с ТВ».
>
> Когда этот телефон показывает экран на ТВ и вы разрешаете этому ТВ управлять им, служба выполняет касания,
> проведения и прокрутку с ТВ, «Назад» и «Домой» и печатает клавиши клавиатуры ТВ в текстовое поле, которое вы
> редактируете.
>
> Чтобы печатать, она читает текстовое поле с фокусом ввода (его текст и курсор; для Tab — какое поле следующее) и
> только пока телефоном управляет разрешённый вами ТВ. Остальной экран она не читает, ничего не собирает, ничего не
> хранит после конца управления и никуда не отправляет: ничего прочитанного не покидает телефон.
>
> Служба ничего не делает, пока вы не разрешите ТВ (один раз или всегда для этого ТВ). Её можно выключить в любой
> момент в Настройках › Специальные возможности.
>
> [Нет, спасибо] [Согласиться и включить]

Ukrainian (values-uk):

> **Керування з ТБ**
>
> Luch використовує API спеціальних можливостей Android (AccessibilityService) для «Luch: керування з ТБ».
>
> Коли цей телефон показує екран на ТБ і ви дозволяєте цьому ТБ керувати ним, служба виконує дотики, проведення й
> гортання з ТБ, «Назад» і «Додому» та друкує клавіші клавіатури ТБ у текстове поле, яке ви редагуєте.
>
> Щоб друкувати, вона читає текстове поле з фокусом введення (його текст і курсор; для Tab — яке поле наступне) і
> лише поки телефоном керує дозволений вами ТБ. Решту екрана вона не читає, нічого не збирає, нічого не зберігає
> після кінця керування та нікуди не надсилає: нічого прочитаного не залишає телефон.
>
> Служба нічого не робить, доки ви не дозволите ТБ (один раз або завжди для цього ТБ). Її можна вимкнути будь-коли в
> Налаштуваннях › Спеціальні можливості.
>
> [Ні, дякую] [Погодитися й увімкнути]

## The Play Console declaration (App content › Sensitive permissions and APIs › Accessibility API)

Answers to paste (English; the Console asks in English):

- **Is your app an accessibility tool (built to help people with disabilities)?** No.
- **Core functionality that uses the API:**
  > Luch shows this phone's screen on a TV or computer running Luch (screen mirroring). The person can let that TV
  > control the phone while it shows the screen: the TV's touch screen, mouse and keyboard act on the phone, so the
  > phone can be used from the TV (for example a tablet or TV with a keyboard driving a phone shown on it). The
  > AccessibilityService carries out the TV's taps, drags, scrolling, Back and Home, and types the TV keyboard's keys
  > into the text field being edited on the phone.
- **Why the Accessibility API is needed:**
  > Android gives an app no other way to make touches, press Back and Home, or type into another app's text field.
  > The service uses dispatchGesture for touches and scrolling, performGlobalAction for Back and Home, and, to type,
  > findFocus(FOCUS_INPUT) with ACTION_SET_TEXT and ACTION_SET_SELECTION on the focused text field only (and, for
  > Tab, focusSearch to move to the next field).
- **What user data is accessed, and how it is used:**
  > Only the text field that has the input focus, while a TV the person allowed controls the phone: its text,
  > selection, whether it is one line and whether it is a password field, used to apply the keys typed. The
  > service receives no accessibility events and reads nothing else on the screen. Nothing is stored or logged, nothing
  > is kept after control ends, and nothing is sent off the device.
- **Prominent disclosure and consent:** the dialog above (`ControlDisclosure`), shown before the person is sent to
  the accessibility settings; consent is the "Agree and turn on" button. A screen recording for the declaration's
  video: a mirror to a TV, the TV asks for control, the notification, the disclosure, the switch in Settings, the
  "May <TV> control this phone?" question, then a tap and typing from the TV.
- **Data safety form:** nothing the service reads is collected (it never leaves the device), so it adds nothing
  there. Keep that true.
- **Privacy policy:** add a paragraph with the same content as the disclosure (what the service reads, that nothing
  leaves the phone).

Russian, for our own reference (the Console takes the English):

- **Основная функция:** Luch показывает экран телефона на ТВ или компьютере с Luch. Человек может разрешить этому ТВ
  управлять телефоном, пока показан экран: сенсорный экран, мышь и клавиатура ТВ действуют на телефоне. Служба
  специальных возможностей выполняет касания, перетаскивания, прокрутку, «Назад» и «Домой» с ТВ и печатает клавиши
  клавиатуры ТВ в редактируемое текстовое поле.
- **Зачем API:** у приложения нет другого способа касаться экрана, нажимать «Назад» и «Домой» или печатать в поле
  другого приложения: dispatchGesture, performGlobalAction, а для печати findFocus(FOCUS_INPUT) с ACTION_SET_TEXT и
  ACTION_SET_SELECTION только для поля с фокусом (и для Tab focusSearch, чтобы перейти к следующему полю).
- **Какие данные:** только текстовое поле с фокусом ввода, пока телефоном управляет разрешённый ТВ: его текст,
  выделение, однострочное ли оно и пароль ли это, для применения нажатых клавиш. События специальных
  возможностей служба не получает, остальной экран не читает; ничего не пишется в журнал, ничего не
  хранится после конца управления и не покидает устройство.

Ukrainian, for our own reference:

- **Основна функція:** Luch показує екран телефона на телевізорі або комп’ютері з Luch. Людина може дозволити цьому ТБ
  керувати телефоном, поки показано екран: сенсорний екран, миша й клавіатура ТБ діють на телефоні. Служба
  спеціальних можливостей виконує дотики, перетягування, гортання, «Назад» і «Додому» з ТБ та друкує клавіші
  клавіатури ТБ у текстове поле, що редагується.
- **Навіщо API:** застосунок не має іншого способу торкатися екрана, натискати «Назад» і «Додому» чи друкувати в полі
  іншого застосунку: dispatchGesture, performGlobalAction, а для друку findFocus(FOCUS_INPUT) з ACTION_SET_TEXT і
  ACTION_SET_SELECTION лише для поля з фокусом (і для Tab focusSearch, щоб перейти до наступного поля).
- **Які дані:** лише текстове поле з фокусом введення, поки телефоном керує дозволений ТБ: його текст, виділення,
  чи воно однорядкове і чи це пароль, щоб застосувати натиснуті клавіші. Подій спеціальних можливостей служба не
  отримує, решту екрана не читає; нічого не пишеться в журнал, нічого не зберігається після кінця керування й не
  залишає пристрій.
