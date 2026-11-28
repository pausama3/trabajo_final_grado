package com.medmanager.ServidorMedManager.util;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;

/**
 * Proporciona la {@link SessionFactory} única de Hibernate para todo el servidor.
 * <p>
 * Crear una SessionFactory es costoso, por lo que se construye una sola vez al
 * cargar la clase a partir de {@code hibernate.cfg.xml} y se comparte entre
 * todos los hilos (es thread-safe). Cada operación abre su propia sesión.
 * <p>
 * Los datos de conexión (URL, usuario y contraseña de MySQL) se pueden cambiar
 * sin recompilar: si junto al JAR, o en la carpeta desde la que se arranca, hay
 * un archivo {@code medmanager.properties}, sus valores sustituyen a los del
 * {@code hibernate.cfg.xml} que va dentro del JAR.
 */
public class HibernateUtil {

    /** Archivo de configuración externo, editable por quien instala el servidor. */
    public static final String ARCHIVO_CONFIG = "medmanager.properties";

    private static final SessionFactory sessionFactory = buildSessionFactory();

    /**
     * Lee la configuración y crea la SessionFactory.
     *
     * @throws ExceptionInInitializerError si no se puede configurar o conectar con la base de datos
     */
    private static SessionFactory buildSessionFactory() {
        try {
            Configuration configuracion = new Configuration().configure("hibernate.cfg.xml");
            aplicarConfiguracionExterna(configuracion);
            return configuracion.buildSessionFactory();
        } catch (Throwable ex) {
            System.err.println("Fallo al inicializar la SessionFactory de Hibernate: " + ex);
            throw new ExceptionInInitializerError(ex);
        }
    }

    /**
     * Si existe {@value #ARCHIVO_CONFIG}, sustituye con sus valores la URL, el
     * usuario y la contraseña de la conexión. Las claves que falten se dejan
     * como estén en {@code hibernate.cfg.xml}.
     */
    private static void aplicarConfiguracionExterna(Configuration configuracion) throws IOException {
        File archivo = buscarArchivoConfig();
        if (archivo == null) {
            System.out.println("No hay " + ARCHIVO_CONFIG + ": se usa la conexión de hibernate.cfg.xml");
            return;
        }
        Properties p = new Properties();
        try (InputStream in = new FileInputStream(archivo)) {
            p.load(in);
        }
        copiar(p, "bd.url", configuracion, "hibernate.connection.url");
        copiar(p, "bd.usuario", configuracion, "hibernate.connection.username");
        copiar(p, "bd.password", configuracion, "hibernate.connection.password");
        // Nunca se muestra la contraseña por consola
        System.out.println("Configuración leída de " + archivo.getAbsolutePath()
                + " (usuario: " + configuracion.getProperty("hibernate.connection.username") + ")");
    }

    /** Copia una clave del archivo externo a Hibernate si tiene valor. */
    private static void copiar(Properties p, String clave, Configuration c, String propiedadHibernate) {
        String valor = p.getProperty(clave);
        if (valor != null && !valor.isBlank()) {
            c.setProperty(propiedadHibernate, valor.trim());
        }
    }

    /**
     * Busca el archivo primero en la carpeta desde la que se ha arrancado el
     * servidor y después en la carpeta donde está el JAR.
     *
     * @return el archivo, o {@code null} si no está en ninguna de las dos
     */
    private static File buscarArchivoConfig() {
        File enDirectorioActual = new File(ARCHIVO_CONFIG);
        if (enDirectorioActual.isFile()) return enDirectorioActual;
        try {
            File jar = new File(HibernateUtil.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            File junto = new File(jar.getParentFile(), ARCHIVO_CONFIG);
            if (junto.isFile()) return junto;
        } catch (Exception ignorada) {
            // si no se puede saber dónde está el JAR, solo vale la carpeta actual
        }
        return null;
    }

    /**
     * @return la SessionFactory compartida
     */
    public static SessionFactory getSessionFactory() {
        return sessionFactory;
    }

    /** Cierra la SessionFactory y libera las conexiones con la base de datos. */
    public static void shutdown() {
        getSessionFactory().close();
    }
}
