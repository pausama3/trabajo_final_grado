# Análisis del código de MedManager

Documento creado el 01/12/2026. Explica qué hacen las tres aplicaciones de `src`, clase por clase
y función por función.

**Cómo se ha hecho:** los apartados 1 a 6 salen de leer una copia del código a la que se le habían
quitado antes todos los comentarios (Java, Kotlin, XML y ficheros de propiedades). Después se ha
comparado el resultado con los comentarios originales (apartado 7). Es una lectura del código: no se
han ejecutado las aplicaciones ni las pruebas. El SQL de `database/Files SQL` solo se ha consultado
para entender las restricciones a las que el código hace referencia.

**Índice**

1. [Visión general](#1-visión-general)
2. [Paquete común `com.medmanager.comun`](#2-paquete-común-commedmanagercomun)
3. [ServidorMedManager](#3-servidormedmanager)
4. [EscritorioMedManager](#4-escritoriomedmanager)
5. [EnfermeriaMedManager](#5-enfermeriamedmanager)
6. [Puntos débiles detectados en el código](#6-puntos-débiles-detectados-en-el-código)
7. [Comparación con los comentarios](#7-comparación-con-los-comentarios)

---

## 1. Visión general

| Aplicación | Tecnología | Quién la usa | Qué hace |
|---|---|---|---|
| `ServidorMedManager` | Java 17, sockets, Hibernate 6.4, MySQL, jBCrypt | Nadie directamente | Atiende a los clientes, comprueba permisos y reglas, y es la única que accede a la base de datos |
| `EscritorioMedManager` | Java 17, Swing, sin dependencias externas en ejecución | Médicos y recepción | Agenda, informes, pacientes y citas |
| `EnfermeriaMedManager` | Android (Kotlin + DTO en Java), minSdk 26, corrutinas | Enfermería | Busca pacientes, muestra su ficha y sus citas de hoy, y anota observaciones |

```
Escritorio (Swing) ──┐
                     ├── TCP 8080, objetos Java serializados ──> Servidor ── Hibernate ──> MySQL
Android (Kotlin) ────┘
```

### Protocolo

- Cada cliente abre **un socket TCP** al puerto 8080 y lo mantiene abierto mientras dura la sesión.
- Todo viaja como un `PaqueteRed` (una cadena `accion` y un `payload`) con serialización de Java.
- Funciona por turnos: el cliente envía una petición y espera la respuesta.
- La respuesta lleva `OK` y el resultado, o `ERROR` y un texto para el usuario.
- La sesión está ligada al socket: no hay token. Si se corta la conexión, hay que volver a hacer login.

### Acciones y permisos

| Acción | Payload enviado | Respuesta OK | Rol |
|---|---|---|---|
| `LOGIN` | `LoginDTO` | `TrabajadorDTO` (sin especialidad) | Sin sesión |
| `BUSCAR_PACIENTES` | `String` | Lista de `PacienteDTO`, 50 como máximo | Los tres (recepción, sin alergias) |
| `AGENDA_MEDICO` | `LocalDate` | Lista de `CitaDTO` del médico conectado | Médico |
| `BUSCAR_INFORMES` | `String` | Lista de `HistorialDTO`, 200 como máximo | Médico |
| `GUARDAR_INFORME` | `InformeDTO` | `HistorialDTO` | Médico |
| `AGENDA_CLINICA` | `LocalDate` | Lista de `CitaDTO` sin datos clínicos | Recepción |
| `LISTAR_MEDICOS` | nada | Lista de `TrabajadorDTO` | Recepción |
| `CREAR_CITA` | `CitaDTO` | `CitaDTO` | Recepción |
| `CANCELAR_CITA` | `Integer` | `CitaDTO` | Recepción |
| `REPROGRAMAR_CITA` | `CitaDTO` | `CitaDTO` | Recepción |
| `GUARDAR_PACIENTE` | `PacienteDTO` (id 0 = alta) | `PacienteDTO` | Recepción |
| `BAJA_PACIENTE` | `Integer` | `String` con el resultado | Recepción |
| `CITAS_PACIENTE_HOY` | `Integer` | Lista de `CitaDTO` | Enfermería |
| `GUARDAR_OBSERVACIONES` | `CitaDTO` | `CitaDTO` | Enfermería |

### Ciclo de una cita

`PENDIENTE` → `REALIZADA` (al guardar el informe) o `CANCELADA` (a mano o por baja del paciente).
Ninguna acción saca una cita de `REALIZADA` o `CANCELADA`. Solo se cancelan, reprograman o anotan
las pendientes.

---

## 2. Paquete común `com.medmanager.comun`

Está **copiado** en los tres proyectos; no es una librería compartida. Los ficheros que comparten son
idénticos byte a byte. A Android le faltan `HistorialDTO` e `InformeDTO`, que no usa. El paquete y el
nombre tienen que coincidir en todos para que la deserialización funcione, y todas las clases que
viajan fijan `serialVersionUID = 1L`.

| Clase | Contenido |
|---|---|
| `Acciones` | Constantes con los nombres de las acciones y de las respuestas `OK` y `ERROR`. Constructor privado |
| `PaqueteRed` | `accion` + `payload`, ambos `final`. El constructor de un argumento deja el payload a `null` |
| `LoginDTO` | Usuario y contraseña en claro |
| `TrabajadorDTO` | Id, nombre, apellidos, rol como texto y especialidad. El constructor de 4 argumentos deja la especialidad a `null` |
| `PacienteDTO` | Datos del paciente. Sin setters. Alergias puede ir a `null` |
| `CitaDTO` | Cita con los nombres del paciente y del médico ya resueltos. Sin setters |
| `HistorialDTO` | Informe ya guardado, con paciente, médico y fecha |
| `InformeDTO` | Lo que envía el médico: cita, diagnóstico, tratamiento y alergias. Campos `final` |

`CitaDTO` tiene tres métodos de fábrica que rellenan solo lo necesario para una petición:

- `nueva(idPaciente, idMedico, fechaHora, motivo)`: id 0, para `CREAR_CITA`.
- `reprogramada(idCita, nuevaFechaHora)`: solo id y fecha, para `REPROGRAMAR_CITA`.
- `conObservaciones(idCita, observaciones)`: solo id y texto, para `GUARDAR_OBSERVACIONES`.

---

## 3. ServidorMedManager

Paquete `com.medmanager.ServidorMedManager`. Capas: arranque → hilo por cliente → permisos →
DAO → entidades. `Conversor` pasa las entidades a DTO a la salida.

### 3.1 `ServidorMedManager` (arranque)

- `main`
  1. Pide la `SessionFactory` para forzar la conexión con MySQL. Si falla con
     `ExceptionInInitializerError`, escribe el error y termina sin abrir el puerto.
  2. Abre un `ServerSocket` en el 8080.
  3. En un bucle infinito acepta clientes y lanza un hilo nuevo con un `ManejadorCliente` para cada uno.
     No hay límite de hilos.

### 3.2 `ManejadorCliente` (un hilo por cliente)

Campos: el socket, un DAO de cada tipo y `sesion`, el `Trabajador` identificado (o `null`).

- `run()` — bucle de atención:
  1. Crea primero el flujo de salida y después el de entrada, y vacía la salida.
  2. Lee un objeto. Si no es `PaqueteRed`, responde error y sigue.
  3. Si la acción no es `LOGIN`: sin sesión responde «Debes iniciar sesión»; con sesión pero sin
     permiso responde «No tienes permiso para esta acción».
  4. Un `switch` lleva cada acción a su método. El `default` responde «Acción desconocida», aunque no
     se alcanza: `Permisos` ya deniega antes las acciones que no conoce.
  5. `IllegalArgumentException` e `IllegalStateException` devuelven su propio mensaje. Cualquier otra
     `RuntimeException` pasa por `ErroresBD`. Ninguna corta la conexión.
  6. `EOFException` significa que el cliente se ha ido. Cualquier otra excepción se escribe en consola.
     El `finally` cierra el socket.
- `procesarLogin`: autentica y guarda la sesión. Si falla, pone `sesion = null`, así que un login
  fallido sobre una conexión ya identificada la cierra. Responde con el DTO de 4 campos.
- `buscarPacientes`: un payload que no sea texto cuenta como vacío. Las alergias se incluyen salvo si
  el rol es `RECEPCIONISTA`.
- `agendaMedico`: usa siempre el id de la sesión, nunca uno enviado por el cliente. Sin fecha, hoy.
- `buscarInformes`: con texto vacío devuelve lista vacía sin consultar.
- `guardarInforme`: exige diagnóstico, convierte los vacíos en `null` y delega en `registrarConsulta`
  con el id del médico conectado.
- `agendaClinica`: todas las citas del día sin alergias ni observaciones.
- `listarMedicos`: médicos con especialidad.
- `crearCita`: comprueba fecha y hora, y que el motivo no pase de 255 caracteres.
- `cancelarCita`: recibe el id y delega en el DAO.
- `reprogramarCita`: comprueba la fecha nueva; del DTO solo usa id y fecha.
- `comprobarFechaHora`: no nula, minutos múltiplos de 15, sin segundos ni nanosegundos, y no pasada.
  No comprueba el horario de apertura.
- `guardarPaciente`: valida DNI o NIE (formato, no la letra), longitudes, email y que la fecha de
  nacimiento no sea futura. Con id 0 da de alta, con alergias `null` y activo; con otro id modifica.
  Nunca usa las alergias ni el `activo` del DTO.
- `bajaPaciente`: da de baja y responde con un texto que indica cuántas citas se han cancelado.
- `citasPacienteHoy`: citas de hoy de un paciente, con datos clínicos.
- `guardarObservaciones`: máximo 2000 caracteres; vacío se guarda como `null` (borra).
- `comprobarTexto`: obligatoriedad y longitud máxima de un campo.
- `vacioANull`: recorta y convierte el vacío en `null`.
- `responder`: escribe un `PaqueteRed` y vacía el flujo.

### 3.3 `Permisos`

Mapa estático acción → roles. `puede(rol, accion)` devuelve `true` solo si la acción está en el mapa
y contiene el rol: lo que no está, se deniega (también `null`). `LOGIN` no figura porque
`ManejadorCliente` lo trata antes.

### 3.4 `Conversor`

Entidad → DTO, con un método `aDTO` sobrecargado:

- `aDTO(Paciente, conAlergias)`: con `false`, alergias a `null`.
- `aDTO(Cita, datosClinicos)`: con `false`, alergias y observaciones a `null`. El motivo siempre sale.
- `aDTO(Historial_Medico)`: el médico se toma del trabajador de la cita.
- `aDTO(Trabajador)`: con especialidad si la tiene. Nunca salen el hash, el DNI ni el usuario.
- `nombreCompleto`: nombre y apellidos.

### 3.5 `ErroresBD`

- `mensajeParaUsuario`: busca la `SQLException` en la cadena de causas y traduce su código:
  - 1062 (duplicado): según la restricción, médico ocupado, paciente ocupado, cita con informe o DNI repetido.
  - 1644 (trigger): el texto del trigger tal cual.
  - 3819 (CHECK): franja o estado.
  - 1142 (sin permiso): mensaje fijo.
  - Otro código: «Error de base de datos (código)». Si no hay `SQLException`, mensaje genérico.
- `buscarSQLException`: recorre `getCause()` hasta encontrarla.

### 3.6 DAO

`IDAO<T>` define `save`, `update`, `findById` y `findAll`. Cada método abre su sesión de Hibernate y
la cierra al terminar. Los que escriben abren transacción, y si algo falla hacen rollback y relanzan
la excepción (salvo `TrabajadorDAO`, ver abajo).

**`TrabajadorDAO`**
- `autenticar`: busca por usuario y compara con `BCrypt.checkpw`. Devuelve el trabajador o `null`.
  Captura **cualquier** excepción y también devuelve `null`.
- `listarMedicos`: médicos con su especialidad cargada, por apellidos y nombre.
- `save` y `update`: son los únicos que se tragan la excepción (la imprimen).

**`PacienteDAO`**
- `buscar`: activos cuyo DNI, nombre, apellidos o «nombre apellidos» contiene el texto; 50 como máximo.
  Con texto vacío devuelve los 50 primeros.
- `modificarDatos`: cambia los datos administrativos de un paciente activo; las alergias no se tocan.
- `darDeBaja`: pone `activo = false` y, en la misma transacción, cancela con un UPDATE masivo sus
  citas pendientes **desde las 00:00 de hoy**, incluidas las de hoy cuya hora ya ha pasado. Las
  pendientes de días anteriores se quedan igual. Devuelve cuántas ha cancelado.
- `save`: alta.

**`CitaDAO`**
- `agendaDeMedico`: citas de un médico en un día, por hora, en cualquier estado.
- `agendaDelDia`: citas de todos los médicos en un día, por hora y apellidos del médico.
- `crear`: exige paciente activo y trabajador médico. Crea la cita `PENDIENTE`. No comprueba si la
  franja está libre: lo impiden las restricciones UNIQUE de la base de datos.
- `cancelar`: solo pendientes.
- `reprogramar`: solo pendientes, con paciente activo y fecha distinta. No cambia el médico.
- `citasDePacienteEnDia`: citas de un paciente en un día.
- `guardarObservaciones`: solo pendientes y solo si la cita es de hoy.

**`HistorialMedicoDAO`**
- `buscarPorPaciente`: informes activos por datos del paciente (esté activo o no); 200 como máximo, los
  más recientes primero dentro de cada paciente.
- `registrarConsulta`: en una transacción comprueba que la cita es del médico y está pendiente,
  **sustituye** las alergias del paciente, marca la cita `REALIZADA` y guarda el informe.
- `findAll`: solo informes activos.

Sin uso en la aplicación: `findById`, `findAll` y `update` de los cuatro DAO, y `save` de todos menos
`PacienteDAO`.

### 3.7 Entidades (`modelo`)

| Entidad | Tabla | Relaciones y detalles |
|---|---|---|
| `Especialidad` | `especialidad` | Nombre y descripción |
| `Trabajador` | `trabajador` | Enum `Rol` (RECEPCIONISTA, ENFERMERO, MEDICO) guardado como texto; `@ManyToOne` a especialidad, opcional |
| `Paciente` | `paciente` | `activo` para la baja lógica |
| `Cita` | `cita` | `@ManyToOne` a paciente y a trabajador; `estado` es un `String` |
| `Historial_Medico` | `historial_medico` | `@ManyToOne` a paciente, `@OneToOne` a cita (única); `activo`; dos constructores, uno pone la fecha actual |

Todas tienen id autonumérico, constructor vacío para Hibernate, constructor con datos, getters y
setters (sin setter del id). Ninguna relación declara `fetch`, así que se aplica el valor por defecto
de JPA: **`EAGER`**. Por eso los DTO se pueden construir con la sesión ya cerrada. La columna
`fecha_hora_activa` no está mapeada: la calcula MySQL.

### 3.8 `HibernateUtil` y configuración

- `sessionFactory`: se crea una vez, al cargar la clase.
- `buildSessionFactory`: lee `hibernate.cfg.xml`, aplica la configuración externa y construye la
  fábrica. Si falla lanza `ExceptionInInitializerError`.
- `aplicarConfiguracionExterna`: si existe `medmanager.properties`, sustituye URL, usuario y
  contraseña. Escribe en consola la ruta y el usuario, no la contraseña.
- `copiar`: copia una propiedad si tiene valor.
- `buscarArchivoConfig`: primero en el directorio actual, después junto al JAR; si no, `null`.
- `getSessionFactory`: la devuelve. `shutdown`: la cierra (nadie lo llama).
- `hibernate.cfg.xml`: MySQL local, SQL no visible, `hbm2ddl.auto = validate` (comprueba que tablas y
  entidades coinciden, no crea nada) y las cinco entidades.
- `pom.xml`: Java 17 y `maven-shade` para generar `MedManagerServidor.jar` ejecutable con todo dentro.

### 3.9 Pruebas

| Clase | Tipo | Qué comprueba |
|---|---|---|
| `ConversorTest` | JUnit, 6 | Que las alergias y observaciones salen o no según el rol |
| `ErroresBDTest` | JUnit, 8 | La traducción de los códigos de MySQL |
| `PermisosTest` | JUnit, 9 | La tabla de permisos |
| `SeguridadTest` | JUnit, 3 | BCrypt: no guarda en claro, compara bien y usa sal aleatoria |
| `ClientePermisos` | `main`, servidor en marcha | PS-01 a PS-07: sin login, login fallido, acciones ajenas al rol, alergias ocultas, acción inventada |
| `ClienteConcurrencia` | `main`, servidor en marcha | PC-01: 20 clientes a la vez. PC-02: un cliente parado no bloquea. PC-03 y PC-04: dos citas en la misma franja, una entra y otra no. Al final cancela las citas creadas |

Las dos últimas tienen una clase interna `Conexion` (socket + `enviar` + `login`).
`ClienteConcurrencia` usa además `Barrera` para que dos hilos envíen a la vez.

---

## 4. EscritorioMedManager

Paquete `com.medmanager.escritorio`. Flujo: `Main` → `LoginFrame` → `DashboardMedico` o
`DashboardRecepcion`. La red nunca se usa para pedir datos desde el hilo de la interfaz: las
peticiones van en un `SwingWorker`.

### 4.1 `Main` y `Validaciones`

- `Main.main`: aplica el aspecto del sistema (si falla, sigue con el de por defecto) y abre el login
  en el hilo de Swing.
- `Validaciones.esDniONie`: 8 dígitos y letra, o X/Y/Z, 7 dígitos y letra. No comprueba que la letra
  sea la correcta. Recorta espacios y acepta minúsculas.
- `Validaciones.esEmail`: algo@algo.algo sin espacios.
- `Validaciones.leerFecha`: `dd/MM/uuuu` estricto (rechaza el 31/02); vacío devuelve `null`.

### 4.2 Paquete `red`

**`ClienteSocket`** — singleton con la conexión.
- `getInstance`: la única instancia.
- `enviarPeticion`: envía una petición y guarda el resultado como usuario actual. Solo sirve para el
  login, porque convierte la respuesta en `TrabajadorDTO`.
- `pedir` (sincronizado): conecta si hace falta, envía, espera y devuelve el payload. Si la respuesta
  es `ERROR` lanza `ErrorServidorException` y la conexión sigue abierta. Si falla la red, cierra.
- `conectar`: no hace nada si ya hay conexión. 3 s para conectar y 10 s para cada respuesta.
- `setHost`: si el servidor cambia, cierra la conexión anterior. `getHost` y `getUsuarioActual` no
  se usan.
- `cerrar`: olvida el usuario y cierra el socket.

**`ErrorServidorException`**: excepción comprobada que distingue «el servidor ha dicho que no» de
«no hay conexión».

### 4.3 `LoginFrame`

- Constructor: campos colocados con coordenadas fijas. El servidor aparece relleno con el último que
  funcionó (`Preferences`) o `localhost`.
- `intentarLogin`: comprueba los vacíos, bloquea el formulario y hace el login en un `SwingWorker`. En
  `done`: si va bien guarda el servidor y abre la pantalla; si no, muestra el mensaje del servidor o
  «Error de conexión con el servidor». Al final desbloquea.
- `abrirPantallaPrincipal`: médico o recepción. Con otro rol avisa y cierra la conexión.

### 4.4 `DashboardBase` (abstracta)

Ventana común: cabecera, menú lateral y zona central con `CardLayout`.

- Constructor: monta las tres zonas y centra la ventana. Cerrarla termina el programa.
- `anadirPantalla`: añade la pantalla y su botón de menú. La primera queda activa.
- `pedirAlServidor(peticion, alRecibir, siFalla)`: pide en segundo plano y entrega el resultado en el
  hilo de Swing. Si falla, muestra un aviso (error del servidor o de conexión) y ejecuta `siFalla` si
  no es `null`. Hay una versión sin `siFalla`.
- `mostrar`: cambia de pantalla y resalta su botón.
- `crearCabecera` y `crearMenu`: logo, usuario y rol; opciones arriba y «Cerrar sesión» abajo.
- `cerrarSesion`: cierra el socket, cierra la ventana y abre el login.
- `LogoPanel.paintComponent`: dibuja una cruz blanca sobre un cuadrado redondeado.

### 4.5 Piezas reutilizables

- `PanelBase`: título, subtítulo, buscador opcional y tabla no editable. Sin buscador,
  `getTxtBusqueda` y `getBtnBuscar` devuelven `null`.
- `SelectorDia`: Anterior, Hoy y Siguiente. `cambiar` guarda el día, actualiza el texto y avisa con
  `alCambiar`. `actualizarTexto` pone la fecha larga en castellano con la inicial en mayúscula.
- `Estilo`: colores, fuentes y métodos de aspecto. `botonMenu` (con efecto al pasar el ratón),
  `marcarSeleccionado`, `esSeleccionado`, `bordeMenu` (barra lateral de 4 px), `botonAccion` y
  `estilizarTabla` (cabecera azul y filas alternas).

### 4.6 `DashboardMedico`

- Constructor: monta Agenda, Pacientes e Informes, y carga la agenda de hoy y los primeros pacientes.
- `cargarAgenda`: pide el día elegido, guarda la lista y llena la tabla.
- `textoAccion`: `PENDIENTE` → «registrar», `REALIZADA` → «registrada», resto → «—».
- `configurarColumnaAccion`: dibuja un botón en las filas pendientes (es solo un dibujo) y detecta el
  clic con un `MouseListener` sobre la tabla. Abre el informe solo si la cita está pendiente.
- `abrirDialogoInforme`: diálogo modal con los datos de la cita y los campos diagnóstico
  (obligatorio), tratamiento y alergias (rellenas con las actuales). Al guardar desactiva el botón; si
  va bien cierra y recarga la agenda y, si había búsqueda, los informes; si falla reactiva el botón.
- `anadirCampoTexto`: etiqueta y área de texto con desplazamiento.
- `buscarPacientes`: tabla con alergias; sin alergias muestra «Ninguna conocida».
- `buscarInformes`: vacía la tabla; con texto vacío no pide nada; avisa si no hay resultados.
- `textoONada`: texto alternativo si está vacío.

### 4.7 `DashboardRecepcion`

Horario de citas: de 8:00 a 20:00 (la última, a las 19:45). Solo lo aplica esta pantalla.

**Agenda**
- `crearBarraAgenda`: selector de día, filtros por médico y paciente, y botones de reprogramar y cancelar.
- `cargarAgenda`: pide el día y lo guarda en `citasDelDia`.
- `mostrarAgendaFiltrada`: filtra en memoria, sin ir al servidor. Guarda lo visible en
  `citasVisibles` para relacionar fila y cita.
- `citaPendienteSeleccionada(accion)`: cita seleccionada, o `null` con aviso si no hay o no está pendiente.
- `reprogramarCitaSeleccionada`: diálogo con día y horas libres del mismo médico. Envía id y fecha nueva.
- `cancelarCitaSeleccionada`: pide confirmación, cancela y recarga agenda y huecos.

**Pacientes**
- `crearBarraPacientes`: botones Dar de baja, Modificar y Nuevo paciente.
- `buscarPacientes`, `pacienteSeleccionado`: llenan la tabla y devuelven el elegido.
- `nuevoPaciente`, `modificarPaciente`: abren `DialogoPaciente`. El doble clic en la tabla también modifica.
- `guardarPaciente`: envía los datos y después busca por su DNI para dejarlo a la vista.
- `bajaPaciente`: confirma, da de baja, muestra el mensaje del servidor y recarga pacientes y agenda.

**Registrar cita**
- `crearPantallaCita`: formulario. Cambiar médico o día recarga las horas.
- `filaFormulario`: etiqueta y campo en una fila.
- `cargarMedicos`: llena los dos desplegables; el del filtro empieza con `null`, «Todos los médicos».
- `buscarPacientesCita`: llena el desplegable de pacientes.
- `fechaElegida`, `aLocalDate`: del selector de fecha a `LocalDate`.
- `recargarHuecos`: horas libres del médico elegido.
- `cargarHorasLibres`: pide la agenda del día, descarta las horas ocupadas (no cuentan las
  canceladas) y las pasadas, y llena el desplegable. Si entretanto se ha cambiado de día o médico,
  ignora la respuesta. No mira si el paciente ya tiene cita: eso lo rechaza el servidor.
- `registrarCita`: exige paciente, médico y hora, y desactiva el botón mientras espera. Vaya bien o
  mal, recarga los huecos.

**Ayudas**: `textoCombo` (texto de cada opción), `normalizar` (quita tildes y mayúsculas),
`etiqueta`, `campoTexto` e `info`.

### 4.8 `DialogoPaciente`

- `mostrar(padre, paciente)`: abre el diálogo modal y devuelve los datos, o `null` si se cancela.
  Con `paciente` a `null` es un alta.
- Constructor: formulario, datos precargados si se modifica y botones. Intro equivale a Guardar.
- `guardar`: obligatorios, DNI, email y fecha. Crea el DTO con alergias `null` (el servidor las ignora).
- `aviso`, `anadir`, `campo`, `nulo`: ayudas.

### 4.9 Pruebas

`ValidacionesTest` (JUnit, 8): DNI, NIE, email y fechas, válidos e incorrectos.

---

## 5. EnfermeriaMedManager

Paquete `com.medmanager.enfermeriamedmanager`. Flujo: `MainActivity` (login) → `BuscadorActivity` →
`FichaActivity` → `ObservacionesActivity`. Las peticiones se hacen en corrutinas con `Dispatchers.IO`.

### 5.1 `red/ClienteSocket.kt`

- `ErrorServidorException`: error de negocio devuelto por el servidor.
- `ClienteSocket` (`object`, instancia única). Por defecto conecta con `10.0.2.2`, que es el propio PC
  visto desde el emulador.
  - `pedir` (sincronizado): igual que en el escritorio, pero solo captura `IOException`.
  - `cambiarServidor`: si cambia la dirección, cierra la conexión.
  - `login`: guarda y devuelve el usuario.
  - `buscarPacientes`, `citasPacienteHoy`, `guardarObservaciones`: una función por acción.
  - `conectar`: 3 s de conexión y 10 s de respuesta.
  - `cerrar`: olvida el usuario y cierra.

### 5.2 `Utilidades.kt`

- Constantes: 2 caracteres mínimos de búsqueda y 2000 máximos de observaciones.
- `edad`: años cumplidos; `hoy` es un parámetro para poder probarla.
- `busquedaValida`, `observacionesValidas`: longitudes sin contar los espacios de los extremos.
- `Activity.volverAlLogin`: abre el login y vacía la pila de pantallas.

### 5.3 `MainActivity` (login)

`onCreate`: ajusta los márgenes a las barras del sistema, recupera el último servidor y prepara el
botón. Al pulsar comprueba los vacíos, cambia de servidor si toca y hace login. Si el rol no es
`ENFERMERO`, cierra y avisa. Si lo es, guarda el servidor, abre el buscador y se cierra. Los errores
salen en un `Toast`.

### 5.4 `BuscadorActivity`

- `onCreate`: sin sesión vuelve al login. Ajusta márgenes (incluido el teclado), saludo, cerrar
  sesión, lista y búsqueda con el botón o el teclado. Recupera los resultados guardados.
- `onSaveInstanceState`: guarda los resultados para cuando se gira la pantalla.
- `buscar`: valida, oculta el teclado y pide. Un error del servidor muestra un `Toast`; un fallo de red
  cierra y vuelve al login.
- `mostrarResultados`: actualiza la lista o muestra «No hay pacientes…».
- `cargando`: indicador y botón.
- `abrirFicha`: pasa el `PacienteDTO` completo en el `Intent`.
- `ocultarTeclado`.

### 5.5 `PacienteAdapter`

Adaptador del `RecyclerView`.
- `mostrar`: cambia la lista y la redibuja entera.
- `Fila`: guarda las vistas de una fila.
- `onCreateViewHolder`, `getItemCount`.
- `onBindViewHolder`: «Apellidos, Nombre», DNI y edad, y alergias en rojo si las hay. Pulsar la fila
  llama a `alPulsar`.

### 5.6 `FichaActivity`

- `onCreate`: recibe el paciente; sin paciente o sin sesión vuelve al login.
- `onResume`: pide las citas cada vez que la pantalla vuelve a verse, también al volver de las observaciones.
- `mostrarIdentidad`: nombre, DNI, nacimiento (se oculta si falta) y teléfono.
- `mostrarAlergias`: tarjeta roja si las hay. Son las del momento de la búsqueda: no se vuelven a pedir.
- `cargarCitas`: pide las citas de hoy, con el mismo tratamiento de errores que el buscador.
- `mostrarCitas`: una tarjeta por cita con el estado en color. El botón de observaciones solo aparece
  si está pendiente.
- `abrirObservaciones`: pasa la `CitaDTO`.

### 5.7 `ObservacionesActivity`

- `textoOriginal`: observaciones con las que se abrió.
- `onCreate`: recibe la cita, muestra el resumen y rellena el texto solo la primera vez (al girar lo
  conserva Android). El botón atrás llama a `salir`.
- `mostrarResumen`: paciente, hora, médico, motivo y alergias (se ocultan si no hay).
- `textoActual`: texto sin espacios en los extremos.
- `guardar`: valida; si no hay cambios cierra sin enviar. Un error del servidor sale en un diálogo y no
  se pierde el texto. Un fallo de red vuelve al login y **sí** se pierde.
- `salir`: mientras guarda no hace nada; con cambios pregunta si se descartan.
- `guardando`: bloquea el formulario.

### 5.8 Recursos, configuración y pruebas

- Manifest: permiso de Internet; solo el login está exportado.
- `colors.xml` y `themes.xml`: tema claro Material 3 con los colores del escritorio.
- `layout`: cuatro pantallas y dos tarjetas (`item_paciente`, `item_cita`).
- `build.gradle.kts`: compileSdk 37. En release la optimización se limita a `androidx`, `kotlin` y
  `kotlinx`, así que las clases de `com.medmanager.comun` no se renombran y la serialización sigue valiendo.
- `UtilidadesTest` (JUnit 4, 9): edad, búsqueda y observaciones. `ExampleInstrumentedTest` (1): la
  plantilla de Android Studio.

---

## 6. Puntos débiles detectados en el código

Salen de leer el código. No se han reproducido ejecutando, y no se ha corregido ninguno.

### Importantes

1. **Escrituras simultáneas que se pisan.** No hay `@Version` ni `@DynamicUpdate`, y Hibernate escribe
   todas las columnas. Si enfermería guarda observaciones a la vez que el médico cierra la consulta,
   el UPDATE de enfermería puede devolver la cita a `PENDIENTE`. Lo mismo puede pasar con las alergias
   si recepción modifica al paciente a la vez (`CitaDAO.guardarObservaciones`,
   `PacienteDAO.modificarDatos`).
2. **Las alergias se sustituyen siempre.** `registrarConsulta` guarda lo que llega: si el médico deja
   el campo vacío, o lo abrió antes de otro cambio, se pierden las anteriores. Además la longitud
   (255) no se valida y el usuario vería «Error de base de datos (código)».
3. **Todo viaja sin cifrar**, incluida la contraseña, y el servidor deserializa cualquier objeto sin
   filtro (`ObjectInputFilter`).
4. **Un fallo de base de datos en el login parece una contraseña incorrecta**, porque `autenticar`
   captura todo y devuelve `null`.
5. **Un paciente dado de baja no se puede recuperar.** La búsqueda solo muestra activos, y volver a
   darlo de alta choca con el DNI único.
6. **Pool de conexiones por defecto de Hibernate**, pensado para pruebas y limitado (10 por defecto).
   Con muchas consultas a la vez podrían fallar peticiones, aunque la memoria recoge la prueba PC-01
   (20 clientes) como superada. Los hilos tampoco tienen límite.
7. **El horario de 8:00 a 20:00 solo lo aplica el escritorio.** El servidor admite una cita a las 3:00.
8. **Se puede registrar la consulta de una cita futura**: ni el servidor ni el escritorio miran la fecha.

### Escritorio

9. `LoginFrame` no fija `setDefaultCloseOperation`: al cerrar la ventana solo se oculta y el proceso
   sigue vivo. Tampoco tiene botón por defecto, así que Intro no envía.
10. Tras perder la conexión, la siguiente petición reconecta sola pero sin sesión, y el servidor
    responde «Debes iniciar sesión». Hay que cerrar sesión a mano. Android sí vuelve al login.
11. «Cerrar sesión» llama a `cerrar()`, sincronizado, desde el hilo de la interfaz: si hay una petición
    en marcha, la ventana se congela hasta que acabe (10 s o más). En Android pasa igual.
12. Al cambiar rápido de día, una respuesta antigua puede llegar después y mostrar la agenda de otro
    día: `cargarAgenda` no lo comprueba, `cargarHorasLibres` sí.
13. Si el servidor rechaza un paciente (DNI repetido, texto largo), el diálogo ya se ha cerrado y hay
    que volver a escribirlo todo.
14. La baja de un paciente no recarga los huecos de «Registrar cita», aunque cancela citas.
15. Si falla la consulta de horas, el texto se queda en «Consultando horas libres…».
16. El diálogo del informe y las tablas interpretan HTML en los datos (por ejemplo, un motivo que
    empiece por `<html>`). Con observaciones largas el diálogo puede no caber.

### Android

17. Al girar el buscador tras una búsqueda sin resultados, el mensaje sale con las comillas vacías:
    el texto del campo se restaura después de `onCreate`.
18. `MainActivity` sustituye el margen de 32dp del diseño por el de las barras; `BuscadorActivity` y
    `ObservacionesActivity` lo suman.
19. Solo se captura `IOException`: una respuesta de otro tipo (`ClassNotFoundException`,
    `ClassCastException`) cerraría la app.
20. El grosor del borde de alergias trunca la densidad antes de multiplicar (`density.toInt() * 2`).

### Menores

21. El servidor nunca llama a `out.reset()`, ni los clientes: `ObjectOutputStream` conserva referencias
    a todo lo enviado y la memoria de cada conexión crece hasta que se cierra.
22. `medmanager.properties` se lee en ISO-8859-1: una contraseña con tildes o ñ guardada en UTF-8 no
    se leería bien.
23. Los caracteres `%` y `_` de las búsquedas actúan como comodines.
24. `cargarMedicos` pide las horas libres dos veces.
25. Sin uso: los métodos de DAO citados en 3.6, `HibernateUtil.shutdown`, `getHost`,
    `getUsuarioActual` y los colores `black`, `white` y `fila_alterna`.

---

## 7. Comparación con los comentarios

Se han leído los comentarios de los tres proyectos después de cerrar los apartados 1 a 6. **El análisis
y los comentarios cuadran en casi todo:** ninguno obliga a corregir lo explicado arriba. Los tipos de payload de
`Acciones`, los permisos, las transacciones, los límites (50, 200, 2000), el orden de los flujos y la
navegación de Android coinciden. Los códigos RN, RNF, RF y CU citados coinciden con
su definición en la memoria con anexos.

**Estado:** el 01/12/2026 se ajustaron los comentarios al código en todos los casos de 7.1, 7.2 y 7.3, salvo las
plantillas en inglés de Android Studio. El código no se tocó. Las tablas recogen lo que decía el comentario
**antes** del ajuste, con su línea de entonces:

### 7.1 Comentarios que no coinciden con el código

| Dónde | Dice | Lo que hace el código |
|---|---|---|
| `DashboardRecepcion.java:643` | «Etiqueta en negrita…» encima de `normalizar` | Es el comentario de `etiqueta`, que está en la línea 653 y se ha quedado sin él |
| `CitaDTO.java:33` (en los tres proyectos) | Alergias «solo visibles para el médico» | También las recibe enfermería, como dice bien la línea 19 |
| `DialogoPaciente.java:34` | Formato de fecha «que se muestra y se acepta» | Solo se usa para mostrar; para aceptar se usa `Validaciones.FECHA` |
| `FichaActivity.kt:109` | «2dp» | Trunca la densidad: solo son 2dp exactos si la densidad es entera |
| `Conversor.java:15`, `CitaDAO.java:27`, `TrabajadorDAO.java:47` | Evitan problemas de carga perezosa fuera de la sesión | Todas las relaciones son `EAGER` (por defecto en `@ManyToOne` y `@OneToOne`), así que no hay carga perezosa. `JOIN FETCH` sirve para ahorrar consultas |
| `Trabajador.java:8` | Usuario, hash y rol: «estos datos nunca salen al cliente» | El rol sí sale, en `TrabajadorDTO`. No salen usuario, hash, DNI ni teléfono |
| `TrabajadorDTO.java:22` (en los tres) | El constructor de 4 argumentos es para «personal no médico» | También se usa en el login de los médicos, que llegan sin especialidad. Afecta igual a la línea 19 |
| `TrabajadorDAO.java:24` y `:37` | `null` si las credenciales no son válidas | También devuelve `null` si falla la base de datos |
| `DashboardRecepcion.java:594` | El servidor «vuelve a comprobar que la franja sigue libre» | No lo comprueba el servidor: lo rechaza MySQL con UNIQUE, como dice bien `CitaDAO:52` |
| `IDAO.java:5` (y «CRUD» en los DAO) | «Operaciones CRUD» que comparten todas las entidades | No hay borrado (a propósito) y `Especialidad` no tiene DAO |

### 7.2 Comentarios correctos, pero incompletos

| Dónde | Matiz |
|---|---|
| `ClienteSocket.java:20` (escritorio) | «Se reabre automáticamente»: se reabre el socket, pero no la sesión (punto 10) |
| `ManejadorCliente.java:66` | `flush()` no es lo que envía la cabecera: el constructor de `ObjectOutputStream` ya la escribe en el socket. La llamada es inofensiva |
| `ManejadorCliente.java:144` | Captura también las `IllegalArgumentException` e `IllegalStateException` que lance una librería, cuyo mensaje no está pensado para el usuario |
| `CitaDAO.java:19` | Parte de las reglas (franja de 15 minutos y fecha no pasada) está en `ManejadorCliente` |
| `DashboardRecepcion.java:381` | «Cancela sus citas pendientes»: solo las de hoy en adelante, como dice bien `PacienteDAO:64`. El aviso al usuario dice lo mismo |
| `MainActivity.kt:52`, `BuscadorActivity.kt:31` | La corrutina se cancela, pero la petición ya enviada termina igualmente |
| `Especialidad.java:8` | «Cada médico puede tener una»: la base de datos la exige a los médicos |
| `ClienteConcurrencia.java:32` | Las citas se cancelan al final solo si nada falla antes: no hay `finally` |
| `colors.xml:20` | `alerta` también se usa para las citas canceladas y como color de error |

### 7.3 Comentarios desfasados o mal colocados

- `ClientePermisos.java:17` y `ClienteConcurrencia.java:25`: citan los apartados 8.2.4 y 8.2.5 de la memoria, que
  en la versión con anexos son el VI.4 y el VI.5.
- `MainActivity.kt:13-14`: `// NUEVO` en dos imports.
- `Trabajador.java:76` y `:86`: «Cambiado de String a Rol».
- `Permisos.java:21`: «iremos añadiendo una fila por acción nueva».
- `hibernate.cfg.xml:18`: «su nueva ruta .modelo».
- `pom.xml` del servidor, línea 20: «sustituye al JUnit 3.8.1 de la plantilla».
- `DashboardRecepcion.java:200-203`: dos Javadoc seguidos; Javadoc solo usa el segundo.
- Plantillas en inglés de Android Studio: `ExampleInstrumentedTest`, `gradle.properties`,
  `backup_rules.xml`, `data_extraction_rules.xml` y `rules.keep`.

### 7.4 Lo que los comentarios no cuentan

Los comentarios describen lo que se pretende, y por eso no aparecen los puntos débiles del apartado 6.
Los más llamativos son las escrituras simultáneas (1), la sustitución de las alergias (2), el horario
que solo aplica el escritorio (7), la consulta de citas futuras (8) y el cierre del login (9).
