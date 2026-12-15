package com.paintshop.quality.ui;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.FileProvider;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.paintshop.quality.R;
import com.paintshop.quality.data.ApiClient;
import com.paintshop.quality.model.TemplateSummary;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

public class TemplateEditActivity extends AppCompatActivity {
    private static final String XLSX_MIME =
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    private ApiClient apiClient;
    private final List<TemplateSummary> templates = new ArrayList<>();
    private TemplateAdapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_template_edit);
        applyWindowInsets();
        apiClient = ApiClient.get(this);
        RecyclerView list = findViewById(R.id.templatesList);
        list.setLayoutManager(new LinearLayoutManager(this));
        adapter = new TemplateAdapter();
        list.setAdapter(adapter);
        findViewById(R.id.templateEditBackButton).setOnClickListener(view -> finish());
        loadTemplates();
    }

    private void loadTemplates() {
        apiClient.listTemplates(new ApiClient.Callback<List<TemplateSummary>>() {
            @Override
            public void onSuccess(List<TemplateSummary> result) {
                templates.clear();
                if (result != null) {
                    templates.addAll(result);
                }
                adapter.notifyDataSetChanged();
            }

            @Override
            public void onError(String message) {
                toast("读取模板列表失败：" + message);
            }
        });
    }

    private void applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content), (view, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
    }

    private void openTemplate(TemplateSummary summary) {
        File dir = new File(getExternalFilesDir(null), "templates");
        if (!dir.exists() && !dir.mkdirs()) {
            toast("无法创建模板保存目录");
            return;
        }
        String safeName = summary.area == null ? "template"
                : summary.area.replaceAll("[^\\u4e00-\\u9fa5A-Za-z0-9_-]", "_");
        File target = new File(dir, safeName + ".xlsx");
        toast("正在下载模板，完成后将自动打开…");
        apiClient.downloadTemplateToFile(summary.area, target, new ApiClient.Callback<File>() {
            @Override
            public void onSuccess(File file) {
                openInEditor(file);
            }

            @Override
            public void onError(String message) {
                toast("下载模板失败：" + message);
            }
        });
    }

    private void openInEditor(File file) {
        Uri uri;
        try {
            uri = FileProvider.getUriForFile(this,
                    getPackageName() + ".fileprovider", file);
        } catch (RuntimeException error) {
            toast("无法共享模板文件，请重试");
            return;
        }
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        Intent edit = new Intent(Intent.ACTION_EDIT)
                .setDataAndType(uri, XLSX_MIME)
                .addFlags(flags);
        Intent view = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, XLSX_MIME)
                .addFlags(flags);
        PackageManager pm = getPackageManager();
        for (Intent intent : new Intent[]{edit, view}) {
            for (ResolveInfo info : pm.queryIntentActivities(intent, 0)) {
                grantUriPermission(info.activityInfo.packageName, uri, flags);
            }
        }
        Intent chooser = pm.resolveActivity(edit, 0) != null
                ? Intent.createChooser(edit, "用WPS/Excel编辑模板")
                : Intent.createChooser(view, "打开模板");
        chooser.addFlags(flags);
        try {
            startActivity(chooser);
        } catch (RuntimeException error) {
            toast("没有可打开xlsx的应用，请安装WPS或Excel");
        }
    }

    private void deleteTemplate(TemplateSummary summary) {
        new AlertDialog.Builder(this)
                .setTitle("删除模板")
                .setMessage("确定删除“" + summary.area + "”的检查模板？删除后将使用系统默认模板。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (dialog, which) ->
                        apiClient.deleteTemplate(summary.area, new ApiClient.Callback<Void>() {
                            @Override
                            public void onSuccess(Void ignored) {
                                toast("模板已删除");
                                loadTemplates();
                            }

                            @Override
                            public void onError(String message) {
                                toast("删除失败：" + message);
                            }
                        }))
                .show();
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private final class TemplateAdapter extends RecyclerView.Adapter<TemplateHolder> {

        @NonNull
        @Override
        public TemplateHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new TemplateHolder(LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_template, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull TemplateHolder holder, int position) {
            TemplateSummary summary = templates.get(position);
            holder.area.setText(summary.area);
            if (summary.uploaded) {
                holder.status.setText("已上传" + (summary.updatedAt.isEmpty()
                        ? "" : "（更新时间：" + summary.updatedAt.replace("T", " ") + "）"));
                holder.actions.setVisibility(View.VISIBLE);
            } else {
                holder.status.setText("未上传（当前使用系统默认模板）");
                holder.actions.setVisibility(View.GONE);
            }
            holder.open.setOnClickListener(view -> openTemplate(summary));
            holder.delete.setOnClickListener(view -> deleteTemplate(summary));
        }

        @Override
        public int getItemCount() {
            return templates.size();
        }
    }

    private static final class TemplateHolder extends RecyclerView.ViewHolder {
        final TextView area;
        final TextView status;
        final View actions;
        final Button open;
        final Button delete;

        TemplateHolder(View itemView) {
            super(itemView);
            area = itemView.findViewById(R.id.itemTemplateArea);
            status = itemView.findViewById(R.id.itemTemplateStatus);
            actions = itemView.findViewById(R.id.itemTemplateActions);
            open = itemView.findViewById(R.id.openTemplateButton);
            delete = itemView.findViewById(R.id.deleteTemplateButton);
        }
    }
}
