# JMA Montezuma — código fuente Android v0.7

Proyecto Android nativo Kotlin con almacenamiento local SQLite y operación prevista sin conexión.

## Incluido en v0.6
- Configuración inicial de administrador y acceso por usuario/contraseña.
- Roles administrador y vendedor; cierre explícito de sesión.
- Gestión de vendedores: alta, activar/desactivar, restablecer contraseña y eliminar con autorización administrativa.
- Registro de productos con precio, existencia, peso opcional, código manual, ITBMS y descuento de producto.
- Registro de clientes con cédula, nombre y correo.
- Ventas con carrito, cobro en efectivo y cambio, o confirmación manual de Yappy.
- Descuento de inventario solo al confirmar la venta; ajustes con motivo e historial.
- Comprobante interno PDF y compartir por Android/Gmail cuando existe cliente.
- Configuración básica del negocio y recibo: nombre, propietario, dirección, teléfono, correo, Yappy, pie del recibo y símbolo de moneda.
- Escáner de códigos de barras por cámara, con lectura local sin conexión mediante ZXing.
- Lectura de productos por lector Bluetooth tipo teclado (campo de código en ventas y productos).
- Anulación y devolución completa con autorización administrativa, motivo obligatorio, reversión de inventario y registro de auditoría.
- Informes por rango de fechas, método de pago y vendedor.
- Cierre y arqueo de caja con efectivo esperado, contado, diferencia e historial.

## Abrir el proyecto
1. Descomprima el ZIP.
2. Abra la carpeta `JMA_MONTEZUMA_POS` en Android Studio.
3. Permita que Android Studio sincronice Gradle y descargue las dependencias necesarias.
4. Para intentar generar el APK, use **Build > Build Bundle(s) / APK(s) > Build APK(s)**.

Configuración declarada: `minSdk 26`, `compileSdk 35`, `targetSdk 35`.

## Importante
Esta es una versión parcial de desarrollo, no la versión final con todos los requisitos aprobados. Aún faltan devoluciones parciales, aislamiento de múltiples negocios, impresión Bluetooth y pruebas completas en un teléfono. El proyecto no se compiló ni probó en Android durante esta sesión. No contiene un APK listo para instalar.


## v0.7.1 – Logo de inicio de sesión
- Se reemplazó el encabezado de texto del acceso por el nuevo logo JMA Montezuma (fondo negro, letras JMA azul eléctrico y nombre Montezuma).
- Se conservaron los campos de usuario y contraseña y el comportamiento de autenticación existente.
- Esta actualización no incluye APK compilado ni prueba en dispositivo Android.
