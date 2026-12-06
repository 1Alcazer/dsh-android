#include <assimp/Exporter.hpp>
#include <assimp/Importer.hpp>
#include <assimp/postprocess.h>
#include <assimp/scene.h>

#include <algorithm>
#include <cfloat>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <string>

static void print_usage() {
    std::fprintf(stderr,
        "Usage:\n"
        "  dsh-cad-convert info <input_model>\n"
        "  dsh-cad-convert convert <input_model> <output_model> [format_id]\n"
        "  dsh-cad-convert formats\n");
}

static void list_formats() {
    Assimp::Exporter exporter;
    size_t n = exporter.GetExportFormatCount();
    std::printf("{\"formats\":[");
    for (size_t i = 0; i < n; i++) {
        const aiExportFormatDesc *d = exporter.GetExportFormatDescription(i);
        if (!d) continue;
        std::printf("%s{\"id\":\"%s\",\"ext\":\"%s\",\"desc\":\"%s\"}",
            i ? "," : "", d->id ? d->id : "", d->fileExtension ? d->fileExtension : "",
            d->description ? d->description : "");
    }
    std::printf("]}\n");
}

static int inspect_model(const char *path) {
    Assimp::Importer importer;
    const aiScene *scene = importer.ReadFile(
        path, aiProcess_Triangulate | aiProcess_JoinIdenticalVertices);
    if (!scene) {
        std::fprintf(stderr, "assimp import failed: %s\n", importer.GetErrorString());
        return 2;
    }

    aiVector3D bmin(FLT_MAX, FLT_MAX, FLT_MAX);
    aiVector3D bmax(-FLT_MAX, -FLT_MAX, -FLT_MAX);
    unsigned long long vertices = 0;
    unsigned long long faces = 0;
    double signed_volume = 0.0;
    double surface_area = 0.0;

    for (unsigned m = 0; m < scene->mNumMeshes; m++) {
        const aiMesh *mesh = scene->mMeshes[m];
        vertices += mesh->mNumVertices;
        for (unsigned v = 0; v < mesh->mNumVertices; v++) {
            const aiVector3D &p = mesh->mVertices[v];
            bmin.x = std::min(bmin.x, p.x); bmin.y = std::min(bmin.y, p.y); bmin.z = std::min(bmin.z, p.z);
            bmax.x = std::max(bmax.x, p.x); bmax.y = std::max(bmax.y, p.y); bmax.z = std::max(bmax.z, p.z);
        }
        faces += mesh->mNumFaces;
        for (unsigned f = 0; f < mesh->mNumFaces; f++) {
            const aiFace &face = mesh->mFaces[f];
            if (face.mNumIndices == 3) {
                const aiVector3D &a = mesh->mVertices[face.mIndices[0]];
                const aiVector3D &b = mesh->mVertices[face.mIndices[1]];
                const aiVector3D &c = mesh->mVertices[face.mIndices[2]];
                aiVector3D ab = b - a;
                aiVector3D ac = c - a;
                aiVector3D cross(
                    ab.y * ac.z - ab.z * ac.y,
                    ab.z * ac.x - ab.x * ac.z,
                    ab.x * ac.y - ab.y * ac.x);
                surface_area += 0.5 * std::sqrt(cross.x * cross.x + cross.y * cross.y + cross.z * cross.z);
                signed_volume += (a.x * (b.y * c.z - b.z * c.y)
                                + a.y * (b.z * c.x - b.x * c.z)
                                + a.z * (b.x * c.y - b.y * c.x)) / 6.0;
            }
        }
    }

    if (vertices == 0) {
        bmin = bmax = aiVector3D(0, 0, 0);
    }

    std::printf(
        "{\"meshes\":%u,\"materials\":%u,\"vertices\":%llu,\"faces\":%llu,"
        "\"bbox\":{\"min\":[%.4f,%.4f,%.4f],\"max\":[%.4f,%.4f,%.4f],\"size\":[%.4f,%.4f,%.4f]},"
        "\"surfaceArea\":%.4f,\"signedVolume\":%.4f}\n",
        scene->mNumMeshes, scene->mNumMaterials, vertices, faces,
        bmin.x, bmin.y, bmin.z, bmax.x, bmax.y, bmax.z,
        bmax.x - bmin.x, bmax.y - bmin.y, bmax.z - bmin.z,
        surface_area, std::fabs(signed_volume));
    return 0;
}

static std::string infer_format(const std::string &out_path) {
    size_t dot = out_path.rfind('.');
    if (dot == std::string::npos) return "stl";
    std::string ext = out_path.substr(dot + 1);
    for (char &c : ext) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    if (ext == "gltf") return "gltf2";
    if (ext == "glb") return "glb2";
    if (ext == "dae") return "collada";
    return ext;
}

static int convert_model(const char *in_path, const char *out_path, const char *fmt_arg) {
    Assimp::Importer importer;
    const aiScene *scene = importer.ReadFile(
        in_path, aiProcess_Triangulate | aiProcess_GenNormals | aiProcess_JoinIdenticalVertices);
    if (!scene) {
        std::fprintf(stderr, "assimp import failed: %s\n", importer.GetErrorString());
        return 2;
    }
    Assimp::Exporter exporter;
    std::string fmt = (fmt_arg && fmt_arg[0]) ? fmt_arg : infer_format(out_path);
    aiReturn rc = exporter.Export(scene, fmt.c_str(), out_path);
    if (rc != aiReturn_SUCCESS) {
        std::fprintf(stderr, "assimp export(%s) failed: %s\n", fmt.c_str(), exporter.GetErrorString());
        return 3;
    }
    std::printf("{\"ok\":true,\"input\":\"%s\",\"output\":\"%s\",\"format\":\"%s\"}\n",
        in_path, out_path, fmt.c_str());
    return 0;
}

int main(int argc, char **argv) {
    if (argc < 2) {
        print_usage();
        return 1;
    }
    if (std::strcmp(argv[1], "formats") == 0) {
        list_formats();
        return 0;
    }
    if (std::strcmp(argv[1], "info") == 0 && argc >= 3) {
        return inspect_model(argv[2]);
    }
    if (std::strcmp(argv[1], "convert") == 0 && argc >= 4) {
        return convert_model(argv[2], argv[3], argc >= 5 ? argv[4] : nullptr);
    }
    print_usage();
    return 1;
}
