# JMA Montezuma — actualización de interfaz v0.4

- Nombre visible actualizado a **JMA Montezuma** (sin POS).
- Nueva paleta oscura con acentos azul eléctrico para acercar la interfaz a la identidad visual acordada.
- Inicio con marca JMA / Montezuma y acceso por usuario y contraseña.
- Panel principal reorganizado por tareas: nueva venta, clientes, productos, inventario, personal, ventas, informes y configuración.
- Acceso rápido a cierre de sesión; al salir se limpia el carrito y el usuario debe volver a identificarse.
- Número de versión Android actualizado a 0.4.

## Conservado de v0.3
- Base de datos SQLite local y funcionamiento sin conexión.
- Alta inicial del administrador y autenticación con contraseñas derivadas mediante PBKDF2.
- Registro de vendedores, productos, clientes y ventas.
- Cobro en efectivo y confirmación manual de Yappy.
- Descuento de existencias al confirmar la venta y auditoría de ajustes manuales.
- Comprobante PDF interno y opción de compartirlo.

## Pendiente / limitaciones conocidas
- No se ha compilado ni probado en un dispositivo Android en esta entrega.
- No incluye todavía escáner por cámara, lector integrado, edición/desactivación completa de vendedores y productos, devoluciones/anulaciones, cierres de caja ni informes avanzados.
- La conexión e impresión Bluetooth real aún no está implementada; la opción es informativa/preparatoria.
- La configuración de negocio, logo comercial y datos fiscales/comerciales aún requiere ampliación.
- Los datos de la base SQLite pertenecen a una sola instalación local; no se ha implementado separación de datos entre varios negocios.

Esta versión es una actualización de interfaz y organización del código, no una versión final de producción.
