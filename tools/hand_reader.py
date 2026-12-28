# -*- coding: utf-8 -*-
"""
برنامج قراءة كف اليد بالكاميرا لحظيًا
بيستخدم OpenCV + MediaPipe فقط
"""
import cv2
import mediapipe as mp
import time
import math

# ---------- تجهيز MediaPipe ----------
mp_hands = mp.solutions.hands
mp_drawing = mp.solutions.drawing_utils

# ---------- فتح الكاميرا الافتراضية (0 = كاميرا اللابتوب الأساسية) ----------
cap = cv2.VideoCapture(0)

# التحقق أن الكاميرا شغالة، ولو مش شغالة نطبع رسالة خطأ ونخرج بأدب
if not cap.isOpened():
    print("خطأ: لم يتم العثور على كاميرا شغالة!")
    print("تأكد أن الكاميرا موصولة، وأنها مش مستخدمة من برنامج تاني (زي Zoom أو Teams).")
    exit()

# ---------- إعدادات اكتشاف اليدين ----------
hands = mp_hands.Hands(
    max_num_hands=2,              # حد أقصى إيدين في نفس الوقت
    min_detection_confidence=0.5, # حساسية اكتشاف الإيد
    min_tracking_confidence=0.5   # حساسية تتبع الإيد بعد اكتشافها
)

# ---------- أرقام نقاط الصوابع في MediaPipe ----------
# كل صباع له 4 نقاط: (نقطة الطرف، المفصل اللي قبلها)
# الإبهام: 1-4 | السبابة: 5-8 | الوسطى: 9-12 | البنصر: 13-16 | الخنصر: 17-20
FINGERS = {
    "thumb":  (4, 3),
    "index":  (8, 6),
    "middle": (12, 10),
    "ring":   (16, 14),
    "pinky":  (20, 18),
}


def dist(p1, p2):
    """حساب المسافة بين نقطتين (عشان نقيس طول الصباع الممدود)"""
    return math.hypot(p1.x - p2.x, p1.y - p2.y)


def count_open_fingers(landmarks):
    """
    عدّ الصوابع المفتوحة:
    الصباع مفتوح لو طرفه أبعد عن المعصم (نقطة 0) من المفصل اللي قبله.
    الطريقة دي شغالة مهما كانت زاوية الإيد.
    بيرجع قائمة من 5 قيم True/False بالترتيب: إبهام، سبابة، وسطى، بنصر، خنصر
    """
    wrist = landmarks[0]
    fingers = []
    for tip, joint in FINGERS.values():
        fingers.append(dist(landmarks[tip], wrist) > dist(landmarks[joint], wrist))
    return fingers


def get_gesture(fingers):
    """التعرف على اسم الإشارة من حالة الصوابع الخمسة"""
    count = sum(fingers)
    if count == 0:
        return "Fist"          # قبضة مقفولة
    if count == 5:
        return "Open Palm"     # كف مفتوح بالكامل
    if fingers == [False, True, True, False, False]:
        return "Peace"         # علامة النصر: السبابة والوسطى بس
    if fingers == [True, False, False, False, False]:
        return "Thumbs Up"     # إبهام لفوق بس
    return ""                  # إشارة مش معروفة


# ---------- متغيرات حساب الـ FPS ----------
prev_time = time.time()
fps = 0.0

# ---------- الحلقة الرئيسية ----------
while True:
    ret, frame = cap.read()
    if not ret:
        print("خطأ: تعذر قراءة إطار من الكاميرا!")
        break

    # عكس الصورة أفقيًا عشان تبان زي المراية
    # (بنعكس قبل المعالجة عشان اسم الإيد يطابق اللي شايفه على الشاشة)
    frame = cv2.flip(frame, 1)

    # تحويل الصورة من BGR إلى RGB (MediaPipe بيشتغل بـ RGB)
    rgb = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)
    results = hands.process(rgb)

    h, w = frame.shape[:2]

    if results.multi_hand_landmarks:
        for hand_landmarks, handedness in zip(results.multi_hand_landmarks, results.multi_handedness):
            # رسم الـ 21 نقطة والخطوط اللي بتوصلهم على الإيد
            mp_drawing.draw_landmarks(
                frame,
                hand_landmarks,
                mp_hands.HAND_CONNECTIONS,
                mp_drawing.DrawingSpec(color=(255, 255, 255), thickness=2),  # الخطوط بيضا
                mp_drawing.DrawingSpec(color=(0, 255, 255), thickness=2),    # النقط صفرا
            )

            # تحديد نص الكف: متوسط المعصم (0) ومفاصل الصوابع (5, 9, 13, 17)
            palm_points = [hand_landmarks[i] for i in (0, 5, 9, 13, 17)]
            cx = int(sum(p.x for p in palm_points) / len(palm_points) * w)
            cy = int(sum(p.y for p in palm_points) / len(palm_points) * h)

            # رسم دايرة خضرا كبيرة على نص الكف
            cv2.circle(frame, (cx, cy), 25, (0, 255, 0), -1)

            # عدّ الصوابع المفتوحة والتعرف على الإشارة
            fingers = count_open_fingers(hand_landmarks.landmark)
            count = sum(fingers)
            gesture = get_gesture(fingers)

            # اسم الإيد: Right أو Left
            label = handedness.classification[0].label

            # كتابة اسم الإيد وعدد الصوابع فوق الكف
            cv2.putText(frame, f"{label}: {count} fingers", (cx - 70, cy - 45),
                        cv2.FONT_HERSHEY_SIMPLEX, 0.7, (0, 255, 0), 2)

            # كتابة اسم الإشارة تحتها (لو الإشارة معروفة)
            if gesture:
                cv2.putText(frame, gesture, (cx - 70, cy - 12),
                            cv2.FONT_HERSHEY_SIMPLEX, 0.9, (0, 255, 255), 2)

    # ---------- حساب الـ FPS وعرضه فوق على الشمال ----------
    current_time = time.time()
    dt = current_time - prev_time
    if dt > 0:
        fps = 0.9 * fps + 0.1 * (1 / dt)  # متوسط متحرك عشان الرقم يبقى ثابت
    prev_time = current_time
    cv2.putText(frame, f"FPS: {int(fps)}", (10, 30),
                cv2.FONT_HERSHEY_SIMPLEX, 0.8, (0, 255, 0), 2)

    # عرض الصورة
    cv2.imshow("Hand Reader", frame)

    # الخروج بدوس حرف Q
    if cv2.waitKey(1) & 0xFF == ord('q'):
        break

# ---------- تنظيف الموارد قبل الخروج ----------
cap.release()
hands.close()
cv2.destroyAllWindows()
print("تم إغلاق البرنامج.")
