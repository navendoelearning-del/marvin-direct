# Marvin Direct v2.0 (Pixel Phone + Pixel Watch)

Natives Sprach-Interface fuer deinen n8n-Hauptagenten **Marvin** (inkl. **Toni** & **Alice**).

## Neu in v2.0
- **Neues Marvin-8-Logo**: Freigestellt als zentraler animierter Sprach-Kern sowie als App-Icon auf Pixel Phone & Pixel Watch.
- **Echte KI-Stimme (`Orus`, `1.22x` Tempo)**: Spielt `audio_base64` (WAV/PCM/MP3 aus Gemini TTS) verzerrungsfrei mit `1.22x` Geschwindigkeit (einstellbar per Slider `0.95x - 1.50x`) ab; automatischer maennlicher On-Device-Fallback bei Funkloch.
- **Mercedes Bluetooth-Freisprech-Routing (HFP/SCO)**: Aktiviert im Fahrzeug automatisch den Kommunikationskanal (`MODE_IN_COMMUNICATION` + SCO-Device + AudioFocus Ducking), sodass Dachhimmel-Mikrofon und Fahrzeuglautsprecher auch bei aktivem Radio/Navi durchkommen (inkl. 1-Tap-Umschalter auf Handy-Lautsprecher).
- **Hoehere Reaktionsfaehigkeit & Stabilitaet**: Schnellere Stille-Erkennung (~950 ms), Partial-Transcript-Recovery, 1-Tap-Barge-In waehrend Marvin spricht, Wake-Lock bei langen Agenten-Recherchen und automatische Zeitzonen-Uebergabe (`timezone`).
