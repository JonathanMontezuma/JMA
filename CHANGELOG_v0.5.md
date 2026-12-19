# JMA Montezuma — actualización v0.5

## Implementado en esta entrega
- Migración SQLite a versión 4 con estado activo/inactivo para cuentas de vendedores.
- Panel de gestión de vendedores: registrar, activar/desactivar, restablecer contraseña y eliminar con autorización administrativa.
- El historial de ventas conserva el nombre de vendedor guardado al momento de cada operación aunque se elimine su cuenta.
- Configuración local del negocio: nombre comercial, propietario, dirección, teléfono, correo y número Yappy.
- Configuración básica del recibo: mensaje al pie y símbolo de moneda.
- El PDF usa el nombre y datos básicos del negocio configurados.
- Se mantiene el funcionamiento local, el login, productos, clientes, cobros en efectivo/Yappy, movimientos de inventario y PDF.

## Pendiente para completar el alcance aprobado
- Rediseño completo de todas las pantallas y flujo de acceso según las referencias visuales aprobadas.
- Escáner de cámara integrado (offline) y pruebas con lector Bluetooth tipo teclado.
- Edición completa de productos, categorías y gestión avanzada de inventario.
- Anulaciones y devoluciones con autorización, auditoría y reversión de stock.
- Informes por fechas, vendedor y métodos de pago; cierre y arqueo de caja.
- Descuentos especiales por cliente registrado y reglas completas de ITBMS.
- Selector/creación de varios negocios con datos aislados por negocio.
- Configuración e impresión Bluetooth real en impresora térmica de 58 mm.
- Pruebas completas en dispositivo Android, respaldo/restauración y validación de seguridad.

## Estado de compilación
Código fuente actualizado. No se compiló ni probó en un teléfono en esta sesión. No es un APK listo para instalar.
