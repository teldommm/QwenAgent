package com.mobiinfer.demo;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import java.io.*;
import java.util.*;
import java.util.function.Consumer;
import org.json.JSONObject;

final class BundleImport {
    static final String MODEL = "models/qwen4-les-hexagon.gguf";
    static final String EXPERTS = "experts-htp-tiled";
    private final ContentResolver resolver;
    private final Uri tree;

    BundleImport(ContentResolver resolver, Uri tree) {
        this.resolver = resolver;
        this.tree = tree;
    }

    private Map<String,String> children(String id) throws IOException {
        if (id == null) throw new IOException("Проверьте структуру папки модели");
        Map<String,String> result = new HashMap<>();
        Uri list = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id);
        try (Cursor c = resolver.query(list, new String[]{Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_DOCUMENT_ID}, null, null, null)) {
            if (c == null) throw new IOException("Нет доступа к папке");
            while (c.moveToNext()) {
                if (result.put(c.getString(0), c.getString(1)) != null)
                    throw new IOException("Повторяющееся имя файла");
            }
        }
        return result;
    }

    static void remove(File f) throws IOException {
        File[] children = f.listFiles();
        if (children != null) for (File child : children) remove(child);
        if (f.exists() && !f.delete()) throw new IOException("Не удалось удалить " + f.getName());
    }

    private void copy(String id, File dest, long limit) throws IOException {
        if (id == null) throw new IOException("Отсутствует " + dest.getName());
        Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, id);
        try (InputStream in = resolver.openInputStream(uri);
             FileOutputStream out = new FileOutputStream(dest)) {
            if (in == null) throw new IOException("Не удалось открыть файл");
            byte[] buffer = new byte[1024*1024];
            long size = 0;
            for (int n; (n = in.read(buffer)) != -1;) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                if ((size += n) > limit) throw new IOException("Превышен размер файла");
                out.write(buffer, 0, n);
            }
            if (size == 0) throw new IOException("Пустой файл " + dest.getName());
            out.getFD().sync();
        }
    }

    void install(File target, Consumer<String> progress) throws Exception {
        File stage = new File(target.getParentFile(), "incoming");
        remove(stage);
        if (target.exists()) throw new IOException("Сначала удалите предыдущую копию");
        Map<String,String> root = children(DocumentsContract.getTreeDocumentId(tree));
        Map<String,String> models = children(root.get("models"));
        Map<String,String> experts = children(root.get(EXPERTS));
        File dir = new File(stage, EXPERTS);
        try {
            if (!dir.mkdirs() || !new File(stage, "models").mkdirs()) throw new IOException("Ошибка создания папок");
            File manifest = new File(dir,"manifest.json");
            copy(experts.get("manifest.json"), manifest, 16L << 20);
            try (DataInputStream in = new DataInputStream(new FileInputStream(manifest))) {
                byte[] json = new byte[(int)manifest.length()];
                in.readFully(json);
                JSONObject meta = new JSONObject(new String(json, "UTF-8"));
                org.json.JSONArray entries = meta.getJSONArray("entries");
                Set<String> names = new TreeSet<>();
                for (int i = 0; i < entries.length(); i++) {
                    JSONObject item = entries.getJSONObject(i);
                    if (!item.getString("tensor_family").matches("ffn_(gate|up|down|gate_up)_exps")) continue;
                    String name = item.optString("repacked_file", "");
                    if (name.isEmpty()) continue;
                    if (!name.matches("layer_[0-9]{3}\\.bin")) throw new IOException("Неподдерживаемый путь в manifest.json");
                    names.add(name);
                }
                if (names.size() != 40 || !experts.keySet().containsAll(names))
                    throw new IOException("Ожидается 40 файлов слоёв Qwen4");
                progress.accept("Копирование GGUF…");
                File model = new File(stage, MODEL);
                copy(models.get(model.getName()), model, 48L << 30);
                try (DataInputStream header = new DataInputStream(new FileInputStream(model))) {
                    if (header.readInt() != 0x47475546) throw new IOException("Неверный заголовок GGUF");
                }
                int i = 0;
                for (String name : names) {
                    progress.accept("Копирование слоя " + (++i) + " из 40");
                    copy(experts.get(name), new File(dir,name), 4L << 30);
                }
            }
            if (!stage.renameTo(target)) throw new IOException("Ошибка завершения импорта");
        } finally { remove(stage); }
    }
}
