package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.CyanLight
import com.example.ui.theme.EmeraldShieldLight
import com.example.ui.theme.RoseLock
import com.example.ui.theme.Slate200
import com.example.ui.theme.Slate400
import com.example.ui.theme.Slate800
import com.example.ui.theme.Slate900
import com.example.ui.theme.Slate950
import com.example.util.BootPrefs
import kotlinx.coroutines.delay

/**
 * Pro 35: Полноэкранная защита входа в родительский режим KidsGuard по единому PIN-коду.
 * Использует тот же общий PIN-код (4–8 цифр), что и разблокировка экрана ребёнка / защита удаления.
 */
@Composable
fun ParentAppEntryPinScreen(
  knownMasterPin: String,
  initialLockoutRemainingMs: Long,
  onVerifyPin: (String) -> Pair<Boolean, String?>
) {
  var pinInput by remember { mutableStateOf("") }
  var errorText by remember { mutableStateOf<String?>(null) }
  var lockoutRemainingMs by remember(initialLockoutRemainingMs) { mutableLongStateOf(initialLockoutRemainingMs) }

  LaunchedEffect(lockoutRemainingMs) {
    if (lockoutRemainingMs > 0L) {
      delay(1_000L)
      lockoutRemainingMs = (lockoutRemainingMs - 1_000L).coerceAtLeast(0L)
      if (lockoutRemainingMs == 0L) {
        errorText = null
      }
    }
  }

  val isLockedOut = lockoutRemainingMs > 0L
  val expectedDots = knownMasterPin.trim().length.coerceIn(4, 8)
  val shownDots = maxOf(expectedDots, pinInput.length).coerceIn(4, 8)
  val isDefaultPinStillUsed = knownMasterPin.trim() == BootPrefs.DEFAULT_PIN

  fun submitCurrentPin(candidate: String) {
    if (isLockedOut) return
    val clean = candidate.trim()
    if (clean.length < 4) {
      errorText = "Введите минимум 4 цифры"
      return
    }
    val (ok, err) = onVerifyPin(clean)
    if (!ok) {
      pinInput = ""
      errorText = err ?: "Неверный PIN-код"
      if (err != null && err.contains("мин", ignoreCase = true)) {
        lockoutRemainingMs = BootPrefs.PIN_LOCKOUT_DURATION_MS
      }
    } else {
      errorText = null
      pinInput = ""
    }
  }

  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(Slate950)
      .statusBarsPadding()
      .navigationBarsPadding()
      .padding(horizontal = 24.dp, vertical = 20.dp)
      .testTag("parent_entry_pin_screen"),
    contentAlignment = Alignment.Center
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .widthIn(max = 380.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
      // Эмблема щита с замком
      Box(
        modifier = Modifier
          .size(72.dp)
          .clip(CircleShape)
          .background(Slate900)
          .border(1.5.dp, CyanLight.copy(alpha = 0.55f), CircleShape),
        contentAlignment = Alignment.Center
      ) {
        Icon(
          imageVector = Icons.Default.Shield,
          contentDescription = null,
          tint = CyanLight,
          modifier = Modifier.size(36.dp)
        )
        Icon(
          imageVector = Icons.Default.Lock,
          contentDescription = null,
          tint = Slate950,
          modifier = Modifier.size(16.dp)
        )
      }

      Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
      ) {
        Text(
          text = "Вход для родителя",
          color = Color.White,
          fontSize = 22.sp,
          fontWeight = FontWeight.Bold
        )
        Text(
          text = "Введите единый PIN-код KidsGuard Pro",
          color = Slate400,
          fontSize = 13.sp,
          textAlign = TextAlign.Center
        )
      }

      // Индикатор введённых цифр (маскированные точки)
      Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(vertical = 8.dp)
      ) {
        for (i in 0 until shownDots) {
          val filled = i < pinInput.length
          Box(
            modifier = Modifier
              .size(if (shownDots > 6) 13.dp else 16.dp)
              .clip(CircleShape)
              .background(
                when {
                  errorText != null -> RoseLock.copy(alpha = if (filled) 1f else 0.25f)
                  filled -> CyanLight
                  else -> Slate800
                }
              )
              .border(
                width = 1.5.dp,
                color = when {
                  errorText != null -> RoseLock
                  filled -> CyanLight
                  else -> Slate400.copy(alpha = 0.45f)
                },
                shape = CircleShape
              )
          )
        }
      }

      // Статус ошибки или таймер блокировки
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .height(36.dp),
        contentAlignment = Alignment.Center
      ) {
        when {
          isLockedOut -> {
            val secTotal = ((lockoutRemainingMs + 999L) / 1000L).coerceAtLeast(1L)
            val mins = secTotal / 60L
            val secs = secTotal % 60L
            Text(
              text = "Ввод временно заблокирован: ${mins}м ${"%02d".format(secs)}с",
              color = AmberWarning,
              fontSize = 12.5.sp,
              fontWeight = FontWeight.SemiBold,
              textAlign = TextAlign.Center
            )
          }
          errorText != null -> {
            Text(
              text = errorText.orEmpty(),
              color = RoseLock,
              fontSize = 12.5.sp,
              fontWeight = FontWeight.SemiBold,
              textAlign = TextAlign.Center
            )
          }
          else -> {
            Text(
              text = "Общий пароль для входа, настроек и разблокировки",
              color = Slate400.copy(alpha = 0.8f),
              fontSize = 11.5.sp,
              textAlign = TextAlign.Center
            )
          }
        }
      }

      Spacer(modifier = Modifier.height(4.dp))

      // Цифровая клавиатура 3x4
      val rows = listOf(
        listOf("1", "2", "3"),
        listOf("4", "5", "6"),
        listOf("7", "8", "9"),
        listOf("⌫", "0", "OK")
      )
      Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxWidth()
      ) {
        rows.forEach { row ->
          Row(
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            row.forEach { key ->
              val isOk = key == "OK"
              val isDel = key == "⌫"
              val bgColor = when {
                isLockedOut -> Slate900.copy(alpha = 0.45f)
                isOk && pinInput.length >= 4 -> EmeraldShieldLight
                isOk -> Slate800
                isDel -> Slate900
                else -> Slate900
              }
              val txtColor = when {
                isLockedOut -> Slate400.copy(alpha = 0.4f)
                isOk && pinInput.length >= 4 -> Slate950
                isDel -> AmberWarning
                else -> Color.White
              }
              Box(
                modifier = Modifier
                  .size(width = 82.dp, height = 60.dp)
                  .clip(RoundedCornerShape(16.dp))
                  .background(bgColor)
                  .border(
                    width = 1.dp,
                    color = if (isOk && pinInput.length >= 4 && !isLockedOut) {
                      EmeraldShieldLight
                    } else {
                      Slate800
                    },
                    shape = RoundedCornerShape(16.dp)
                  )
                  .clickable(enabled = !isLockedOut) {
                    when {
                      isDel -> {
                        if (pinInput.isNotEmpty()) {
                          pinInput = pinInput.dropLast(1)
                        }
                        errorText = null
                      }
                      isOk -> {
                        submitCurrentPin(pinInput)
                      }
                      else -> {
                        if (pinInput.length < 8) {
                          val next = pinInput + key
                          pinInput = next
                          errorText = null
                          // Авто-вход ТОЛЬКО при точном совпадении с известным актуальным PIN (поддержка 4–8 цифр!)
                          if (BootPrefs.shouldAutoSubmitPinDigit(next, knownMasterPin)) {
                            submitCurrentPin(next)
                          }
                        }
                      }
                    }
                  }
                  .testTag("parent_pin_key_$key"),
                contentAlignment = Alignment.Center
              ) {
                Text(
                  text = key,
                  color = txtColor,
                  fontSize = if (isOk) 17.sp else 22.sp,
                  fontWeight = FontWeight.Bold
                )
              }
            }
          }
        }
      }

      if (isDefaultPinStillUsed) {
        Spacer(modifier = Modifier.height(4.dp))
        Text(
          text = "Стандартный PIN: 1234 • Рекомендуем изменить его после входа",
          color = Slate200.copy(alpha = 0.7f),
          fontSize = 11.sp,
          textAlign = TextAlign.Center
        )
      }
    }
  }
}
