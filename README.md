# PcDrop

Transfiere archivos (documentos, fotos, vídeos…) desde tu móvil Android a tu PC (Windows o Linux) por WiFi, con todo el proceso visible en tiempo real.

El proyecto tiene dos partes:

| Parte | Carpeta | Tecnología |
|-------|---------|------------|
| App Android | `app/` | Kotlin + Jetpack Compose (Material 3) |
| Receptor para el PC | `pc/receiver.py` | Python 3.8+ (solo biblioteca estándar) |

---

## Características

- **Detección automática en tiempo real:** el móvil muestra los ordenadores disponibles en cuanto aparecen en la red y los quita cuando desaparecen.
- **Autoconexión:** si ya te conectaste antes a un PC (con su PIN), la app se conecta sola al detectarlo.
- **Elección de carpeta del PC desde el móvil:** navegación por carpetas, subir de nivel y crear carpetas nuevas.
- **Carpeta de destino modificable durante la transferencia:** el archivo en curso termina en la carpeta anterior y los siguientes van a la nueva. Cada archivo indica a qué carpeta se envió.
- **Progreso en tiempo real:** barra por archivo y total, velocidad, tiempo restante y estado de la conexión.
- **Control de la cola:** añadir archivos en cualquier momento, cancelar uno o todos, reintentar los fallidos y limpiar los terminados.
- **Nombres repetidos:** si ya existe un archivo con ese nombre en el PC, se guarda como `nombre (1).ext`.
- **Escritura segura:** el PC escribe en un archivo `.part` y solo lo renombra cuando llega completo; si se corta la conexión, el parcial se borra.
- **Protección por PIN** de 6 dígitos.

---

## Pantallas de la app

1. **Espera:** "Esperando conexión con un ordenador…". Lista de PCs detectados (toca uno e introduce el PIN) y botón "Conectar por IP".
2. **Carpeta de destino:** explorador de carpetas del PC. Botón "Usar esta carpeta".
3. **Transferencia:** carpeta actual (con botón "Cambiar carpeta"), progreso total, lista de archivos con su estado, y botones "Añadir archivos", "Limpiar" y "Cancelar todo".

Si se pierde la conexión con el PC, la app vuelve a la pantalla de espera.

---

## Requisitos

- **PC:** Windows o Linux con Python 3.8 o superior.
- **Móvil:** Android 8.0 (API 26) o superior.
- **Red:** móvil y PC en la misma red WiFi/LAN.
- **Desarrollo:** Android Studio reciente con JDK 17. El proyecto usa AGP 8.7.3, Kotlin 2.0.21 y Gradle 8.9 (el wrapper ya está incluido).

---

## Puesta en marcha

### 1. En el PC

```bash
cd pc
python receiver.py
```

(En Linux puede que tengas que usar `python3`.)

Verás algo así:

```
====================================================
 PcDrop receptor - MI-PC (Windows)
 PIN para el móvil : 123456
 IP(s) de este PC  : 192.168.1.20  (puerto 45455)
 Esperando al móvil... (Ctrl+C para salir)
====================================================
```

- El PIN se genera la primera vez y se guarda en `~/.pcdrop_pin`. Para generar uno nuevo: `python receiver.py --new-pin`.
- Para usar otro puerto: `python receiver.py --port 50000` (solo útil con "Conectar por IP"; la detección automática usa el puerto que anuncia el PC).
- En Windows, la primera vez saldrá el aviso del firewall: permite el acceso en redes privadas.

### 2. En Android Studio

1. File → Open y elige la carpeta del proyecto (la que contiene `settings.gradle.kts`).
2. Espera a que termine la sincronización de Gradle (necesita internet la primera vez).
3. Conecta el móvil con la depuración USB activada y pulsa Run.

### 3. Usar la app

1. Abre PcDrop en el móvil. Aparecerá tu PC en la lista.
2. Tócalo e introduce el PIN que muestra el PC.
3. Elige la carpeta de destino y pulsa "Usar esta carpeta".
4. Pulsa "Añadir archivos" y selecciona lo que quieras enviar. La transferencia empieza sola.
5. Para cambiar de carpeta mientras se envía, pulsa "Cambiar carpeta".

---

## Estructura del proyecto

```
PcDrop/
├── README.md
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
├── gradlew / gradlew.bat
├── gradle/wrapper/
├── pc/
│   └── receiver.py                  # servidor para Windows/Linux
└── app/
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        └── java/com/example/pcdrop/
            ├── MainActivity.kt      # punto de entrada
            ├── Net.kt               # protocolo de red con el PC
            ├── PcDropViewModel.kt   # estado, descubrimiento, cola de envío
            └── Screens.kt           # pantallas en Jetpack Compose
```

---

## Cómo funciona

### Descubrimiento

El PC emite cada segundo un paquete UDP broadcast al puerto `45454` con este JSON:

```json
{"app": "pcdrop", "v": 1, "name": "MI-PC", "os": "Windows", "port": 45455}
```

El móvil escucha ese puerto (con un `MulticastLock` para que Android no filtre los paquetes) y considera que un PC ha desaparecido si no oye nada de él durante 4 segundos.

### Protocolo de transferencia

Servidor TCP en el puerto `45455`. **Cada petición usa su propia conexión.** La primera línea es un JSON terminado en `\n` con la operación y el PIN; la respuesta es otra línea JSON con `"ok": true/false`.

| Operación | Petición (además de `op` y `pin`) | Respuesta |
|-----------|-----------------------------------|-----------|
| `hello` | — | `name`, `os`, `home` |
| `ls` | `path` (vacío = inicio y unidades) | `path`, `parent`, `entries[{name, path}]` |
| `mkdir` | `parent`, `name` | `path` |
| `put` | `dest`, `name`, `size`, seguido de `size` bytes | `saved_as`, `path` |

Como las peticiones son independientes, se puede explorar carpetas mientras se envían archivos. La app envía un `hello` cada 2 segundos para comprobar que el PC sigue ahí; tras 3 fallos seguidos se desconecta.

### Carpeta de destino cambiante

La carpeta se lee justo cuando empieza cada archivo, no al añadirlo a la cola. Por eso un cambio de carpeta solo afecta a los archivos que aún no han empezado.

---

## Seguridad

- Sin el PIN, el PC rechaza cualquier petición. Tras 5 intentos fallidos desde una misma IP, bloquea esa IP durante un minuto.
- **Los datos viajan sin cifrar** por la red local. No lo uses en WiFis públicas o que no controles.
- Quien tenga el PIN puede explorar carpetas del PC y escribir archivos en ellas. No compartas el PIN y ejecuta `receiver.py` solo cuando lo necesites.

---

## Solución de problemas

**El PC no aparece en la app**
- Comprueba que móvil y PC están en la misma red (algunas redes de invitados aíslan los dispositivos).
- Permite Python en el firewall de Windows (redes privadas).
- Usa "Conectar por IP" e introduce la IP que muestra `receiver.py`.
- La detección automática supone una red tipo `/24` (192.168.x.x). En otras redes, usa la conexión por IP.

**"PIN incorrecto"**
- Comprueba el PIN que muestra la consola del PC. Si ejecutaste `--new-pin`, el anterior ya no vale.

**"No se pudo conectar con el PC"**
- Asegúrate de que `receiver.py` está en marcha y de que el firewall no bloquea el puerto TCP `45455`.

**La transferencia se corta con la app en segundo plano**
- La app no usa un servicio en primer plano. La pantalla se mantiene encendida mientras se envía, pero si cambias de app o bloqueas el móvil, Android puede cerrar la transferencia. Déjala en primer plano hasta que termine.

---

## Limitaciones y mejoras posibles

- Solo envía del móvil al PC (no al revés).
- Sin cifrado (TLS).
- Sin servicio en primer plano ni notificación de progreso.
- Sin reanudación de transferencias interrumpidas: un archivo cortado se reenvía entero.
- El explorador de carpetas oculta las carpetas que empiezan por punto.

---

## Licencia

Proyecto personal sin licencia específica. Úsalo y modifícalo libremente.